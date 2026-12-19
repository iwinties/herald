namespace Herald.TizenInstaller.App;

public static class Program
{
    public static async Task<int> Main(string[] args)
    {
        using var cts = new CancellationTokenSource();
        return await CliCommandRouter.RunAsync(args, ct: cts.Token).ConfigureAwait(false);
    }
}
