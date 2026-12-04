namespace CallGiaDinh;

internal static class Program
{
    [STAThread]
    private static void Main(string[] args)
    {
        ApplicationConfiguration.Initialize();
        using var window = new PhoneWindow();
        if (args.Contains("--smoke-test"))
        {
            window.Shown += (_, _) => window.BeginInvoke(window.Close);
        }
        Application.Run(window);
    }
}
