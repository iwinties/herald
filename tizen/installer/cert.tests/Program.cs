namespace Herald.TizenInstaller.Cert.Tests;

public static class Program
{
    public static async Task<int> Main()
    {
        return await CertificateTests.RunAllAsync().ConfigureAwait(false);
    }
}
