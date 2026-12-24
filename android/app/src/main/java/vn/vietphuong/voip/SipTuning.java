package vn.vietphuong.voip;

import android.util.Log;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.linphone.core.Core;
import org.linphone.core.Factory;
import org.linphone.core.PayloadType;

/**
 * Cấu hình âm thanh cho mạng yếu. Phải gọi trước khi Core bắt đầu cuộc gọi.
 *
 * Lọc ồn và tự cân bằng âm lượng do đường thoại VOICE_COMMUNICATION của Android đảm nhiệm
 * (Linphone tự mở luồng thu này và chuyển chế độ MODE_IN_COMMUNICATION khi có cuộc gọi), chất lượng
 * phụ thuộc phần cứng từng máy. Không bật thêm AGC phần mềm để tránh hai tầng xử lý gây méo.
 */
final class SipTuning {
    /** Thứ tự ưu tiên; mọi codec khác bị tắt. G.722/PCMA/PCMU là dự phòng khi Opus không qua được. */
    private static final List<String> CODECS = Arrays.asList("opus", "g722", "pcma", "pcmu");
    private static final String OPUS_FMTP =
            "useinbandfec=1;usedtx=1;maxaveragebitrate=24000;stereo=0;sprop-stereo=0";

    /** Video: chỉ H.264 (xem VideoPlan.CODEC_ORDER); mọi codec video khác bị tắt. */
    private static final List<String> VIDEO_CODECS = Arrays.asList(VideoPlan.CODEC_ORDER);

    private SipTuning() {
    }

    /**
     * Khai báo codec và giới hạn video. Không mở camera ở đây: camera chỉ mở khi cuộc gọi có hình
     * và người dùng đã bấm bật.
     */
    static void applyVideo(Core core) {
        PayloadType[] available = core.getVideoPayloadTypes();
        if (available == null || available.length == 0) return;
        List<PayloadType> ordered = new ArrayList<>();
        for (String codec : VIDEO_CODECS) {
            for (PayloadType payload : available) {
                if (!codec.equalsIgnoreCase(payload.getMimeType())) continue;
                if (payload.enable(true) != 0) Log.w("CallGiaDinh", "Không bật được codec video " + codec);
                ordered.add(payload);
            }
        }
        // Không có H.264 trên máy: tắt mọi codec video để cuộc gọi chỉ là thoại, không rớt.
        if (ordered.isEmpty()) {
            for (PayloadType payload : available) payload.enable(false);
            Log.w("CallGiaDinh", "Máy không có H.264: cuộc gọi chỉ là thoại");
            return;
        }
        for (PayloadType payload : available) {
            if (VIDEO_CODECS.contains(payload.getMimeType().toLowerCase(java.util.Locale.ROOT))) continue;
            payload.enable(false);
            ordered.add(payload);
        }
        core.setVideoPayloadTypes(ordered.toArray(new PayloadType[0]));
        core.setPreferredVideoDefinition(Factory.instance().createVideoDefinition(VideoPlan.WIDTH, VideoPlan.HEIGHT));
        core.setPreferredFramerate(VideoPlan.FPS);
        // Upload theo mức do CallSession đặt trước mỗi lần bật camera; download cố định đủ lớn.
        core.setDownloadBandwidth(VideoQuality.DOWNLOAD_KBPS);
        core.setVideoAdaptiveJittcompEnabled(true);
    }

    static void apply(Core core) {
        PayloadType[] available = core.getAudioPayloadTypes();
        List<PayloadType> ordered = new ArrayList<>();
        for (String codec : CODECS) {
            for (PayloadType payload : available) {
                if (!codec.equalsIgnoreCase(payload.getMimeType())) continue;
                if ("opus".equals(codec)) {
                    payload.setRecvFmtp(OPUS_FMTP);
                    payload.setSendFmtp(OPUS_FMTP);
                }
                if (payload.enable(true) != 0) Log.w("CallGiaDinh", "Không bật được codec " + codec);
                ordered.add(payload);
            }
        }
        // SDK thiếu toàn bộ codec mong muốn thì giữ nguyên mặc định còn hơn không gọi được.
        if (ordered.isEmpty()) return;
        for (PayloadType payload : available) {
            if (CODECS.contains(payload.getMimeType().toLowerCase(java.util.Locale.ROOT))) continue;
            payload.enable(false);
            ordered.add(payload);
        }
        core.setAudioPayloadTypes(ordered.toArray(new PayloadType[0]));
        core.setUploadPtime(20);
        core.setDownloadPtime(20);
        // Bộ đệm jitter thích ứng và tự hạ bitrate theo báo cáo RTCP.
        core.setAudioAdaptiveJittcompEnabled(true);
        core.setAudioJittcomp(60);
        core.setAdaptiveRateControlEnabled(true);
        // Máy có khử vọng phần cứng thì Linphone dùng phần cứng, không chạy chồng bộ phần mềm.
        core.setEchoCancellationEnabled(true);
        core.setEchoLimiterEnabled(false);
        core.setAgcEnabled(false);
        // Đủ dài để một lần chuyển Wi-Fi ↔ di động không làm rớt cuộc gọi.
        core.setNortpTimeout(45);
    }
}
