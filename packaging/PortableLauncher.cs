using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.IO.Compression;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

[assembly: AssemblyProduct("giantsRemote")]
[assembly: AssemblyTitle("giantsRemote")]
[assembly: AssemblyDescription("giantsRemote · 远程桌面")]

internal static class PortableLauncher
{
    private const string PayloadHash = "__PAYLOAD_SHA256__";
    private static readonly int Workers = Math.Min(8, Environment.ProcessorCount);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr FindWindow(string className, string windowName);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern uint RegisterWindowMessage(string name);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr SendMessageTimeout(IntPtr window, uint message, UIntPtr wParam,
        IntPtr lParam, uint flags, uint timeoutMs, out UIntPtr result);

    // A second launch only asks the current session to show its UI. Never
    // unpack another copy or start another host when the first one is hidden.
    private static bool ShowExistingWorkbench()
    {
        var window = FindWindow("giantsRemote.Workbench.Tray.v1", null);
        if (window == IntPtr.Zero) return false;
        var message = RegisterWindowMessage("giantsRemote.ShowWorkbench.v1");
        UIntPtr result;
        return message != 0 && SendMessageTimeout(window, message, UIntPtr.Zero, IntPtr.Zero,
            0x0002, 1000, out result) != IntPtr.Zero && result.ToUInt64() == 1;
    }

    [STAThread]
    private static int Main(string[] args)
    {
        if (args.Length == 1 && args[0] == "--verify-payload")
        {
            try { CheckPayload(); return 0; }
            catch { return 1; }
        }
        if (args.Length != 0) return 2;
        if (ShowExistingWorkbench()) return 0;
        Application.EnableVisualStyles();
        using (var window = new Form())
        {
            window.Text = "giantsRemote";
            window.Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
            window.ClientSize = new Size(360, 100);
            window.FormBorderStyle = FormBorderStyle.FixedDialog;
            window.MaximizeBox = false;
            window.StartPosition = FormStartPosition.CenterScreen;
            window.BackColor = Color.FromArgb(28, 28, 30);
            var label = new Label { Text = "正在打开 giantsRemote…", ForeColor = Color.White,
                AutoSize = true, Location = new Point(24, 24) };
            window.Controls.Add(label);
            window.Shown += delegate {
                ThreadPool.QueueUserWorkItem(delegate {
                    try
                    {
                        OpenApplication();
                        window.BeginInvoke(new Action(window.Close));
                    }
                    catch (Exception error)
                    {
                        try
                        {
                            string logs = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "JavaRemote");
                            Directory.CreateDirectory(logs);
                            File.WriteAllText(Path.Combine(logs, "launcher-error.log"), error.ToString(), Encoding.UTF8);
                        }
                        catch { }
                        window.BeginInvoke(new Action(delegate {
                            MessageBox.Show(window, "应用启动失败。错误详情已保存到本机应用日志。",
                                "giantsRemote", MessageBoxButtons.OK, MessageBoxIcon.Error);
                            window.Close();
                        }));
                    }
                });
            };
            Application.Run(window);
        }
        return 0;
    }

    private static void OpenApplication()
    {
        for (int attempt = 0; ; attempt++)
        {
            try
            {
                string app = Prepare();
                var launch = new ProcessStartInfo(Path.Combine(app, "giantsRemote.exe")) {
                    WorkingDirectory = app, UseShellExecute = false
                };
                // Allow a confirmed update to replace only the originally launched portable file.
                string original = Application.ExecutablePath;
                launch.EnvironmentVariables["GIANTSREMOTE_PORTABLE"] = original;
                using (var stream = File.OpenRead(original))
                    launch.EnvironmentVariables["GIANTSREMOTE_ORIGINAL"] = Digest(stream);
                Process.Start(launch);
                return;
            }
            catch (IOException)
            {
                if (attempt >= 2) throw;
            }
            catch (System.ComponentModel.Win32Exception)
            {
                if (attempt >= 2) throw;
            }
            Thread.Sleep(400);
        }
    }

    private static Stream Resource(string name)
    {
        var stream = Assembly.GetExecutingAssembly().GetManifestResourceStream(name);
        if (stream == null) throw new IOException("Missing resource");
        return stream;
    }

    private static string Digest(Stream stream)
    {
        using (var hash = new SHA256Cng())
            return BitConverter.ToString(hash.ComputeHash(stream)).Replace("-", "").ToLowerInvariant();
    }

    private static void CheckPayload()
    {
        using (var input = Resource("payload.zip"))
            if (Digest(input) != PayloadHash) throw new IOException("Invalid payload");
    }

    private static string Prepare()
    {
        string root = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "JavaRemote", "packages");
        Directory.CreateDirectory(root);
        if ((File.GetAttributes(root) & FileAttributes.ReparsePoint) != 0) throw new IOException("Invalid package location");
        string target = Path.Combine(root, PayloadHash);
        using (var mutex = new Mutex(false, "Local\\JavaRemote-Package-" + PayloadHash))
        {
            bool locked;
            try { locked = mutex.WaitOne(TimeSpan.FromMinutes(2)); }
            catch (AbandonedMutexException) { locked = true; }
            if (!locked) throw new IOException("Package is busy");
            try
            {
                // A cache hit has already checked every installed file against the
                // embedded manifest. Only read the ZIP when it will be extracted.
                if (Directory.Exists(target) && VerifyFiles(target)) return target;
                CheckPayload();
                if (Directory.Exists(target)) Directory.Move(target, target + ".previous-" + Guid.NewGuid().ToString("N"));
                string temporary = Path.Combine(root, ".preparing-" + Guid.NewGuid().ToString("N"));
                Directory.CreateDirectory(temporary);
                ExtractFiles(temporary);
                if (!VerifyFiles(temporary)) throw new IOException("Package files changed");
                Directory.Move(temporary, target);
                return target;
            }
            catch (AggregateException error)
            {
                // Keep transient file sharing errors eligible for the launcher's retry.
                throw new IOException("Package preparation failed", error.Flatten());
            }
            finally { mutex.ReleaseMutex(); }
        }
    }

    private static void ExtractFiles(string temporary)
    {
        // ZipArchive shares its stream position across entries. Give each worker
        // an independent resource stream and a disjoint set of entry indices.
        Parallel.For(0, Workers, worker => {
            using (var input = Resource("payload.zip"))
            using (var archive = new ZipArchive(input, ZipArchiveMode.Read))
            {
                for (int i = worker; i < archive.Entries.Count; i += Workers)
                {
                    var entry = archive.Entries[i];
                    string file = Contained(temporary, entry.FullName);
                    if (entry.FullName.EndsWith("/")) { Directory.CreateDirectory(file); continue; }
                    Directory.CreateDirectory(Path.GetDirectoryName(file));
                    using (var source = entry.Open())
                    using (var destination = new FileStream(file, FileMode.CreateNew, FileAccess.Write, FileShare.None))
                        source.CopyTo(destination);
                }
            }
        });
    }

    private static string Contained(string root, string name)
    {
        if (Path.IsPathRooted(name) || name.Contains(":")) throw new IOException("Invalid package entry");
        string full = Path.GetFullPath(Path.Combine(root, name.Replace('/', Path.DirectorySeparatorChar)));
        if (!full.StartsWith(Path.GetFullPath(root) + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase))
            throw new IOException("Invalid package path");
        return full;
    }

    private static bool VerifyFiles(string root)
    {
        if ((File.GetAttributes(root) & FileAttributes.ReparsePoint) != 0) return false;
        var files = new List<KeyValuePair<string, string>>();
        var directories = new HashSet<string>(StringComparer.OrdinalIgnoreCase) { Path.GetFullPath(root) };
        bool hasLauncher = false;
        using (var input = Resource("payload.sha256"))
        using (var reader = new StreamReader(input, Encoding.UTF8))
        {
            string line;
            while ((line = reader.ReadLine()) != null)
            {
                int separator = line.IndexOf('\t');
                if (separator != 64) throw new IOException("Invalid package manifest");
                string name = line.Substring(separator + 1);
                if (name.Equals("giantsRemote.exe", StringComparison.OrdinalIgnoreCase)) hasLauncher = true;
                string file = Contained(root, name);
                string parent = Path.GetDirectoryName(file);
                while (directories.Add(parent))
                {
                    var directory = new DirectoryInfo(parent);
                    if (!directory.Exists || (directory.Attributes & FileAttributes.ReparsePoint) != 0) return false;
                    parent = Path.GetDirectoryName(parent);
                }
                files.Add(new KeyValuePair<string, string>(file, line.Substring(0, separator)));
            }
        }
        if (!hasLauncher) throw new IOException("Incomplete package manifest");
        var options = new ParallelOptions { MaxDegreeOfParallelism = Workers };
        var result = Parallel.ForEach(files, options, (entry, state) => {
            var file = new FileInfo(entry.Key);
            if (!file.Exists || (file.Attributes & FileAttributes.ReparsePoint) != 0) { state.Stop(); return; }
            using (var source = file.OpenRead())
                if (Digest(source) != entry.Value) state.Stop();
        });
        return result.IsCompleted;
    }
}
