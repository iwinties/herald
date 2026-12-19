namespace Herald.TizenInstaller.App.Tests;

public static class Program
{
    public static async Task<int> Main()
    {
        return await AppAndWizardTests.RunAllAsync().ConfigureAwait(false);
    }
}
