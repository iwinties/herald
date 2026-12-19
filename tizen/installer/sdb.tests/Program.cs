namespace Herald.TizenInstaller.Sdb.Tests;

public static class Program
{
    public static async Task<int> Main()
    {
        Console.WriteLine("Running Herald.TizenInstaller.Sdb.Tests...");
        SdbAndDiscoveryTests.TestSuiteResult result = await SdbAndDiscoveryTests.RunAllAsync().ConfigureAwait(false);
        Console.WriteLine($"Summary: {result.Passed} passed, {result.Failed} failed.");
        return result.Failed == 0 ? 0 : 1;
    }
}
