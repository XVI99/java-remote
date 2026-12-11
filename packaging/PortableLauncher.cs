using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.IO.Compression;
using System.Reflection;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Windows.Forms;

internal static class PortableLauncher
{
    private const string PayloadHash = "__PAYLOAD_SHA256__";

    [STAThread]
    private static int Main(string[] args)
    {
        if (args.Length == 1 && args[0] == "--verify-payload")
        {
            try { CheckPayload(); return 0; }
            catch { return 1; }
        }
        if (args.Length != 0) return 2;
        Application.EnableVisualStyles();
        using (var window = new Form())
        {
            window.Text = "JavaRemote";
            window.Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
            window.ClientSize = new Size(360, 100);
            window.FormBorderStyle = FormBorderStyle.FixedDialog;
            window.MaximizeBox = false;
            window.StartPosition = FormStartPosition.CenterScreen;
            window.BackColor = Color.FromArgb(28, 28, 30);
            var label = new Label { Text = "正在打开 JavaRemote…", ForeColor = Color.White,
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
                            MessageBox.Show(window, "应用启动失败。错误详情已保存在本机 JavaRemote 日志中。",
                                "JavaRemote", MessageBoxButtons.OK, MessageBoxIcon.Error);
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
                Process.Start(new ProcessStartInfo(Path.Combine(app, "JavaRemote.exe")) {
                    WorkingDirectory = app, UseShellExecute = false
                });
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
        using (var hash = SHA256.Create())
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
                CheckPayload();
                if (Directory.Exists(target) && VerifyFiles(target)) return target;
                if (Directory.Exists(target)) Directory.Move(target, target + ".previous-" + Guid.NewGuid().ToString("N"));
                string temporary = Path.Combine(root, ".preparing-" + Guid.NewGuid().ToString("N"));
                Directory.CreateDirectory(temporary);
                using (var input = Resource("payload.zip"))
                using (var archive = new ZipArchive(input, ZipArchiveMode.Read))
                {
                    foreach (var entry in archive.Entries)
                    {
                        string file = Contained(temporary, entry.FullName);
                        if (entry.FullName.EndsWith("/")) { Directory.CreateDirectory(file); continue; }
                        Directory.CreateDirectory(Path.GetDirectoryName(file));
                        using (var source = entry.Open())
                        using (var destination = new FileStream(file, FileMode.CreateNew, FileAccess.Write, FileShare.None))
                            source.CopyTo(destination);
                    }
                }
                if (!VerifyFiles(temporary)) throw new IOException("Package files changed");
                Directory.Move(temporary, target);
                return target;
            }
            finally { mutex.ReleaseMutex(); }
        }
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
        using (var input = Resource("payload.sha256"))
        using (var reader = new StreamReader(input, Encoding.UTF8))
        {
            string line;
            while ((line = reader.ReadLine()) != null)
            {
                int separator = line.IndexOf('\t');
                if (separator != 64) throw new IOException("Invalid package manifest");
                string file = Contained(root, line.Substring(separator + 1));
                if (!File.Exists(file) || (File.GetAttributes(file) & FileAttributes.ReparsePoint) != 0) return false;
                using (var source = new FileStream(file, FileMode.Open, FileAccess.Read, FileShare.Read))
                    if (Digest(source) != line.Substring(0, separator)) return false;
            }
        }
        return true;
    }
}
