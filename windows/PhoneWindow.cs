using System.Media;
using System.Net;
using System.Net.Security;
using System.Text.RegularExpressions;
using SIPSorcery.Media;
using SIPSorcery.Net;
using SIPSorcery.SIP;
using SIPSorcery.SIP.App;
using SIPSorceryMedia.Windows;

namespace CallGiaDinh;

internal sealed class PhoneWindow : Form
{
    private readonly TextBox host = new() { PlaceholderText = "sip.vietphuong.io.vn" };
    private readonly TextBox extension = new() { PlaceholderText = "101", MaxLength = 6 };
    private readonly TextBox password = new() { UseSystemPasswordChar = true, MaxLength = 96 };
    private readonly CheckBox tls = new() { Text = "SIP TLS + SRTP", Checked = true, AutoSize = true };
    private readonly TextBox destination = new() { PlaceholderText = "102", MaxLength = 6 };
    private readonly Label registrationStatus = new() { AutoSize = true, Text = "Chưa đăng nhập" };
    private readonly Label callStatus = new() { AutoSize = true, Text = "Sẵn sàng" };
    private readonly Button connect = new() { Text = "Đăng nhập", AutoSize = true };
    private readonly Button dial = new() { Text = "Gọi", AutoSize = true, Enabled = false };
    private readonly Button answer = new() { Text = "Nghe", AutoSize = true, Enabled = false };
    private readonly Button end = new() { Text = "Kết thúc", AutoSize = true, Enabled = false };
    private readonly System.Windows.Forms.Timer ring = new() { Interval = 1500 };
    private SIPTransport? transport;
    private SIPRegistrationUserAgent? registration;
    private SIPUserAgent? agent;
    private SIPServerUserAgent? incoming;
    private SIPServerUserAgent? answering;
    private SIPEndPoint? serverPeer;
    private string login = "", registrar = "", secret = "";
    private bool secure, inCall;
    private int callGeneration;

    public PhoneWindow()
    {
        Text = "Call Gia đình";
        AutoScaleMode = AutoScaleMode.Font;
        Font = new Font("Segoe UI", 11);
        ClientSize = new Size(504, 410);
        MinimumSize = new Size(430, 440);
        StartPosition = FormStartPosition.CenterScreen;
        var layout = new TableLayoutPanel
        {
            Dock = DockStyle.Fill, Padding = new Padding(22), ColumnCount = 2,
            AutoScroll = true, BackColor = Color.FromArgb(244, 248, 251)
        };
        layout.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 118));
        layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        Controls.Add(layout);
        AddRow(layout, "Tổng đài", host);
        AddRow(layout, "Máy lẻ", extension);
        AddRow(layout, "Mật khẩu SIP", password);
        AddRow(layout, "Kết nối", tls);
        AddRow(layout, "Tài khoản", connect);
        AddRow(layout, "", registrationStatus);
        AddRow(layout, "Gọi máy lẻ", destination);
        var actions = new FlowLayoutPanel { AutoSize = true, WrapContents = true };
        actions.Controls.AddRange([dial, answer, end]);
        AddRow(layout, "", actions);
        AddRow(layout, "", callStatus);

        ring.Tick += (_, _) => SystemSounds.Asterisk.Play();
        connect.Click += (_, _) => { if (agent is null) Connect(); else Disconnect(); };
        dial.Click += async (_, _) => await PlaceCall();
        answer.Click += async (_, _) => await AnswerCall();
        end.Click += (_, _) => EndCall();
        FormClosing += (_, _) => Disconnect();
    }

    private static void AddRow(TableLayoutPanel layout, string label, Control control)
    {
        var row = layout.RowCount++;
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.Controls.Add(new Label { Text = label, AutoSize = true, Anchor = AnchorStyles.Left }, 0, row);
        control.Dock = DockStyle.Fill;
        control.Margin = new Padding(3, 4, 3, 6);
        layout.Controls.Add(control, 1, row);
    }

    private static bool ValidNumber(string value) => Regex.IsMatch(value, @"\A[1-9][0-9]{2,5}\z");

    private static bool IsPrivateIPv4(IPAddress address)
    {
        if (address.AddressFamily != System.Net.Sockets.AddressFamily.InterNetwork) return false;
        var parts = address.GetAddressBytes();
        return parts[0] == 10 || (parts[0] == 172 && parts[1] is >= 16 and <= 31)
            || (parts[0] == 192 && parts[1] == 168);
    }

    private void Connect()
    {
        var hostname = host.Text.Trim();
        var number = extension.Text.Trim();
        secure = tls.Checked;
        var validHost = secure
            ? Uri.CheckHostName(hostname) == UriHostNameType.Dns && hostname.Contains('.')
            : IPAddress.TryParse(hostname, out var address) && IsPrivateIPv4(address);
        if (!validHost || !ValidNumber(number) || password.Text.Length is < 20 or > 96)
        {
            registrationStatus.Text = "Kiểm tra máy lẻ, mật khẩu và địa chỉ.";
            return;
        }

        login = number + "-windows";
        registrar = hostname + (secure ? ":5061;transport=tls" : ":5060");
        secret = password.Text;
        try
        {
            transport = new SIPTransport();
            var local = new IPEndPoint(IPAddress.Any, 0);
            if (secure)
                transport.AddSIPChannel(new SIPTLSChannel(local,
                    remoteCertificateValidation: (_, _, _, errors) => errors == SslPolicyErrors.None));
            else
                transport.AddSIPChannel(new SIPUDPChannel(local));

            var current = new SIPUserAgent(transport, null);
            agent = current;
            current.OnIncomingCall += (_, request) =>
            {
                if (!SamePeer(request.RemoteSIPEndPoint, serverPeer)) return;
                OnUi(current, () => Offer(current, request));
            };
            current.ServerCallCancelled += (call, _) => OnUi(current, () => RemoteCancelled(call));
            current.ServerCallRingTimeout += call => OnUi(current, () => RemoteCancelled(call));
            current.OnCallHungup += _ => OnUi(current, () => ResetCall("Cuộc gọi đã kết thúc."));
            registration = new SIPRegistrationUserAgent(transport, login, secret, "sip:" + registrar, 120,
                registerFailureRetryInterval: 15);
            registration.RegistrationSuccessful += (_, response) =>
            {
                serverPeer = response.RemoteSIPEndPoint;
                OnUi(current, () =>
                {
                    registrationStatus.Text = "Đã đăng nhập máy lẻ " + number;
                    UpdateButtons();
                });
            };
            registration.RegistrationFailed += (_, _, _) => OnUi(current, () =>
            {
                Disconnect();
                registrationStatus.Text = "Đăng nhập thất bại. Kiểm tra tài khoản và bật Windows trên tổng đài.";
            });
            registration.RegistrationTemporaryFailure += (_, _, _) => OnUi(current, () =>
            {
                serverPeer = null;
                registrationStatus.Text = "Mất kết nối. Đang thử lại…";
                UpdateButtons();
            });
            host.Enabled = extension.Enabled = password.Enabled = tls.Enabled = false;
            connect.Text = "Đăng xuất";
            registrationStatus.Text = "Đang kết nối…";
            registration.Start();
        }
        catch (Exception)
        {
            Disconnect();
            registrationStatus.Text = "Không khởi tạo được kết nối SIP.";
        }
    }

    private static bool SamePeer(SIPEndPoint? incomingPeer, SIPEndPoint? registeredPeer) =>
        incomingPeer is not null && registeredPeer is not null
        && incomingPeer.Protocol == registeredPeer.Protocol
        && incomingPeer.Address.Equals(registeredPeer.Address) && incomingPeer.Port == registeredPeer.Port;

    private void OnUi(SIPUserAgent current, Action action)
    {
        if (IsDisposed || !IsHandleCreated) return;
        try
        {
            BeginInvoke(() => { if (agent == current) action(); });
        }
        catch (InvalidOperationException) { }
    }

    private void Offer(SIPUserAgent current, SIPRequest request)
    {
        var call = current.AcceptCall(request);
        if (incoming is not null || inCall)
        {
            call.Reject(SIPResponseStatusCodesEnum.BusyHere, null);
            return;
        }
        incoming = call;
        callStatus.Text = "Cuộc gọi từ " + request.Header.From.FromURI.User;
        WindowState = FormWindowState.Normal;
        Activate();
        SystemSounds.Asterisk.Play();
        ring.Start();
        UpdateButtons();
    }

    private VoIPMediaSession OpenAudio()
    {
        var audio = new WindowsAudioEndPoint(new AudioEncoder());
        return new VoIPMediaSession(new VoIPMediaSessionConfig
        {
            MediaEndPoint = audio.ToMediaEndPoints(),
            RtpSecureMediaOption = secure ? RtpSecureMediaOptionEnum.SdpCryptoNegotiation : RtpSecureMediaOptionEnum.None
        });
    }

    private async Task PlaceCall()
    {
        var current = agent;
        var target = destination.Text.Trim();
        if (current is null || serverPeer is null || !ValidNumber(target) || target + "-windows" == login)
        {
            callStatus.Text = "Nhập số máy lẻ khác để gọi.";
            return;
        }
        inCall = true;
        int generation = ++callGeneration;
        callStatus.Text = "Đang gọi " + target + "…";
        UpdateButtons();
        try
        {
            var connected = await current.Call($"sip:{target}@{registrar}", login, secret, OpenAudio(), 60);
            if (generation != callGeneration) return;
            if (connected) callStatus.Text = "Đang đàm thoại với " + target;
            else ResetCall("Không kết nối được cuộc gọi.");
        }
        catch (Exception)
        {
            if (generation == callGeneration)
            {
                current.Cancel();
                ResetCall("Không mở được âm thanh hoặc kết nối SIP.");
            }
        }
    }

    private async Task AnswerCall()
    {
        if (agent is not { } current || incoming is not { } call) return;
        incoming = null;
        answering = call;
        inCall = true;
        int generation = ++callGeneration;
        ring.Stop();
        UpdateButtons();
        try
        {
            var connected = await current.Answer(call, OpenAudio());
            if (generation != callGeneration) return;
            answering = null;
            if (connected) callStatus.Text = "Đang đàm thoại";
            else ResetCall("Cuộc gọi đã kết thúc.");
        }
        catch (Exception)
        {
            if (generation == callGeneration)
            {
                if (!call.IsCancelled) call.Reject(SIPResponseStatusCodesEnum.TemporarilyUnavailable, null);
                ResetCall("Không mở được mic hoặc loa.");
            }
        }
    }

    private void RemoteCancelled(ISIPServerUserAgent call)
    {
        if (incoming == call || answering == call) ResetCall("Cuộc gọi đã dừng.");
    }

    private void EndCall()
    {
        if (incoming is { } call) call.Reject(SIPResponseStatusCodesEnum.BusyHere, null);
        else if (agent?.IsCallActive == true) agent.Hangup();
        else if (answering is { IsCancelled: false } pending) pending.Reject(SIPResponseStatusCodesEnum.BusyHere, null);
        else if (agent?.IsCalling == true) agent.Cancel();
        ResetCall("Cuộc gọi đã kết thúc.");
    }

    private void ResetCall(string status)
    {
        callGeneration++;
        incoming = answering = null;
        inCall = false;
        ring.Stop();
        callStatus.Text = status;
        UpdateButtons();
    }

    private void UpdateButtons()
    {
        dial.Enabled = serverPeer is not null && incoming is null && !inCall;
        answer.Enabled = incoming is not null;
        end.Enabled = incoming is not null || inCall;
        end.Text = incoming is not null ? "Từ chối" : "Kết thúc";
    }

    private void Disconnect()
    {
        serverPeer = null;
        EndCall();
        var oldAgent = agent;
        agent = null;
        registration?.Stop();
        registration = null;
        oldAgent?.Dispose();
        transport?.Shutdown();
        transport = null;
        secret = "";
        host.Enabled = extension.Enabled = password.Enabled = tls.Enabled = true;
        connect.Text = "Đăng nhập";
        registrationStatus.Text = "Chưa đăng nhập";
    }
}
