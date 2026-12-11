// mssqlapi Windows service host 1.0.0. .NET Framework 4.x and Windows APIs only.
// Compile with the built-in Framework64 csc.exe; Java/JDBC architecture is independent.
using System;
using System.ComponentModel;
using System.Configuration;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Security.Principal;
using System.ServiceProcess;
using System.Text;
using System.Threading;

public sealed class MssqlApiService : ServiceBase
{
    private Process child;
    private IntPtr job = IntPtr.Zero;
    private volatile bool stopping;
    private volatile bool running;
    private readonly ManualResetEvent ready = new ManualResetEvent(false);
    private readonly ManualResetEvent exited = new ManualResetEvent(false);
    private readonly object logLock = new object();
    private string logFile;

    public MssqlApiService()
    {
        ServiceName = "mssqlapi";
        CanStop = true;
        CanShutdown = true;
        AutoLog = false;
    }
    public static void Main() { ServiceBase.Run(new MssqlApiService()); }

    protected override void OnStart(string[] args)
    {
        stopping = false; running = false; ready.Reset(); exited.Reset();
        try
        {
            string work = FullPath(Setting("WorkingDirectory"), AppDomain.CurrentDomain.BaseDirectory);
            string java = FullPath(Setting("JavaPath"), work);
            string jar = FullPath(Setting("JarPath"), work);
            string config = FullPath(Setting("ConfigPath"), work);
            string logDirectory = Path.Combine(work, "logs");
            Directory.CreateDirectory(logDirectory);
            logFile = Path.Combine(logDirectory, "service-host.log");
            using (WindowsIdentity identity = WindowsIdentity.GetCurrent())
                Log("Starting host 1.0.0 as " + identity.Name);
            if (!Directory.Exists(work)) throw new DirectoryNotFoundException(work);
            foreach (string file in new string[] { java, jar, config })
                if (!File.Exists(file)) throw new FileNotFoundException("File not found", file);
            Log("Java: " + java + "; working directory: " + work);
            job = CreateKillOnCloseJob();
            var start = new ProcessStartInfo();
            start.FileName = java;
            start.Arguments = "-Dfile.encoding=UTF-8 " + Quote(jar, true) + " " + Quote(config, false);
            start.WorkingDirectory = work;
            start.UseShellExecute = false;
            // A private console in service session 0 allows a normal CTRL+C shutdown.
            start.CreateNoWindow = false;
            start.RedirectStandardOutput = true;
            start.RedirectStandardError = true;
            start.StandardOutputEncoding = Encoding.UTF8;
            start.StandardErrorEncoding = Encoding.UTF8;
            child = new Process();
            child.StartInfo = start;
            child.OutputDataReceived += Output;
            child.ErrorDataReceived += ErrorOutput;
            child.Exited += ChildExited;
            child.EnableRaisingEvents = true;
            if (!child.Start()) throw new InvalidOperationException("Java did not start");
            if (!AssignProcessToJobObject(job, child.Handle))
                throw new Win32Exception(Marshal.GetLastWin32Error(), "AssignProcessToJobObject failed");
            child.BeginOutputReadLine();
            child.BeginErrorReadLine();
            RequestAdditionalTime(25000);
            int state = WaitHandle.WaitAny(new WaitHandle[] { ready, exited }, 20000);
            if (state != 0 || child.HasExited)
                throw new InvalidOperationException("Java did not report HTTPS startup within 20 seconds. See service-host.log.");
            running = true;
            if (child.HasExited) throw new InvalidOperationException("Java exited during startup");
            Log("Service running; Java PID=" + child.Id);
        }
        catch (Exception error)
        {
            stopping = true; running = false;
            Log("START FAILED: " + error.ToString());
            CleanupChild(false);
            ExitCode = 1;
            throw;
        }
    }
    private void Output(object sender, DataReceivedEventArgs e)
    {
        if (e.Data == null) return;
        Log("java: " + e.Data);
        // Main prints this only after HttpsServer.start(). SQL is checked by the website separately.
        if (e.Data.IndexOf(" mssqlapi ", StringComparison.Ordinal) >= 0 && e.Data.Contains(" HTTPS port ") && e.Data.Contains(", allowed ips: ")) ready.Set();
    }
    private void ErrorOutput(object sender, DataReceivedEventArgs e)
    {
        if (e.Data != null) Log("java stderr: " + e.Data);
    }
    private void ChildExited(object sender, EventArgs args)
    {
        exited.Set();
        if (!running || stopping) return;
        running = false;
        Log("Java unexpectedly exited. Stopping host with failure so SCM recovery can restart it.");
        // A crash of the host closes the job handle too, so Java cannot outlive its service.
        Environment.Exit(1);
    }
    protected override void OnStop()
    {
        stopping = true; running = false;
        RequestAdditionalTime(25000);
        Log("Stop requested");
        CleanupChild(true);
        Log("Service stopped");
    }
    protected override void OnShutdown()
    {
        stopping = true; running = false;
        CleanupChild(true);
    }
    private void CleanupChild(bool graceful)
    {
        Process process = child;
        try
        {
            if (process != null && !process.HasExited)
            {
                if (graceful)
                {
                    bool signalled = SendCtrlC(process.Id);
                    if (signalled) Log("CTRL+C sent to Java");
                    if (!signalled || !process.WaitForExit(15000))
                        Log("Java did not stop gracefully; terminating the service job");
                }
                if (!process.HasExited)
                {
                    process.Kill();
                    if (!process.WaitForExit(5000)) throw new InvalidOperationException("Java termination timed out");
                }
            }
        }
        catch (Exception error)
        {
            Log("Stop cleanup: " + error.Message);
            try { if (process != null && !process.HasExited) process.Kill(); } catch { }
        }
        finally
        {
            if (job != IntPtr.Zero) { CloseHandle(job); job = IntPtr.Zero; }
            if (process != null)
            {
                process.Exited -= ChildExited;
                process.OutputDataReceived -= Output;
                process.ErrorDataReceived -= ErrorOutput;
                process.Dispose();
            }
            child = null;
        }
    }
    private static bool SendCtrlC(int processId)
    {
        if (!AttachConsole((uint)processId)) return false;
        try
        {
            // Ignore CTRL+C in this service host; Java keeps its own normal console handler.
            if (!SetConsoleCtrlHandler(IntPtr.Zero, true)) return false;
            return GenerateConsoleCtrlEvent(0, 0);
        }
        finally { FreeConsole(); }
    }
    private static string Setting(string name)
    {
        string value = ConfigurationManager.AppSettings[name];
        if (String.IsNullOrWhiteSpace(value)) throw new ConfigurationErrorsException("Missing setting: " + name);
        return value;
    }
    private static string FullPath(string path, string baseDirectory)
    {
        return Path.GetFullPath(Path.IsPathRooted(path) ? path : Path.Combine(baseDirectory, path));
    }
    private static string Quote(string path, bool jar)
    {
        if (path.IndexOf('"') >= 0) throw new ArgumentException("Invalid quote in path");
        return (jar ? "-jar " : "") + "\"" + path + "\"";
    }
    private void Log(string message)
    {
        if (logFile == null) return;
        lock (logLock)
        {
            try
            {
                if (File.Exists(logFile) && new FileInfo(logFile).Length > 5000000)
                {
                    if (File.Exists(logFile + ".3")) File.Delete(logFile + ".3");
                    for (int n = 2; n >= 1; n--)
                        if (File.Exists(logFile + "." + n)) File.Move(logFile + "." + n, logFile + "." + (n + 1));
                    File.Move(logFile, logFile + ".1");
                }
                File.AppendAllText(logFile, DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss.fff") + " " + message + Environment.NewLine, Encoding.UTF8);
            }
            catch { /* Never let a log write terminate the service or the output reader. */ }
        }
    }

    // Windows Job Object: terminate this service's Java if the host itself terminates.
    [StructLayout(LayoutKind.Sequential)]
    private struct BasicLimit
    {
        public long PerProcessUserTimeLimit, PerJobUserTimeLimit;
        public uint LimitFlags;
        public UIntPtr MinimumWorkingSetSize, MaximumWorkingSetSize;
        public uint ActiveProcessLimit;
        public UIntPtr Affinity;
        public uint PriorityClass, SchedulingClass;
    }
    [StructLayout(LayoutKind.Sequential)]
    private struct IoCounters
    {
        public ulong ReadOperationCount, WriteOperationCount, OtherOperationCount;
        public ulong ReadTransferCount, WriteTransferCount, OtherTransferCount;
    }
    [StructLayout(LayoutKind.Sequential)]
    private struct ExtendedLimit
    {
        public BasicLimit BasicLimitInformation;
        public IoCounters IoInfo;
        public UIntPtr ProcessMemoryLimit, JobMemoryLimit, PeakProcessMemoryUsed, PeakJobMemoryUsed;
    }
    private static IntPtr CreateKillOnCloseJob()
    {
        IntPtr handle = CreateJobObject(IntPtr.Zero, null);
        if (handle == IntPtr.Zero) throw new Win32Exception(Marshal.GetLastWin32Error());
        var limit = new ExtendedLimit();
        limit.BasicLimitInformation.LimitFlags = 0x2000; // JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        if (!SetInformationJobObject(handle, 9, ref limit, (uint)Marshal.SizeOf(typeof(ExtendedLimit))))
        {
            int error = Marshal.GetLastWin32Error(); CloseHandle(handle); throw new Win32Exception(error);
        }
        return handle;
    }
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr CreateJobObject(IntPtr attributes, string name);
    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetInformationJobObject(IntPtr job, int type, ref ExtendedLimit info, uint length);
    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);
    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool TerminateJobObject(IntPtr job, uint exitCode);
    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool CloseHandle(IntPtr handle);
    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool AttachConsole(uint processId);
    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool FreeConsole();
    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetConsoleCtrlHandler(IntPtr handler, bool add);
    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GenerateConsoleCtrlEvent(uint controlEvent, uint processGroupId);
}
