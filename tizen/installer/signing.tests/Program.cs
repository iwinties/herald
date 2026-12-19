namespace Herald.TizenInstaller.Signing.Tests;

public static class Program
{
    public static async Task<int> Main()
    {
        try
        {
            int passed = await SigningAndReleaseTests.RunAllAsync().ConfigureAwait(false);
            Console.WriteLine($"ALL {passed} Tizen signing & release tests PASSED.");
            return 0;
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine("TEST FAILURE: " + ex);
            return 1;
        }
    }
}
