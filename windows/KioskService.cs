// The Windows service of the kiosk. It runs as SYSTEM from the start of Windows on, also when nobody is signed in,
// and keeps "LabControlStudentAgent.exe --service" from its own folder running. A student can end neither of the two.
// Compiled with C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe, so only C# 5.
using System;
using System.ComponentModel;
using System.IO;
using System.IO.Pipes;
using System.Reflection;
using System.Runtime.InteropServices;
using System.ServiceProcess;
using System.Text;
using System.Threading;
using Microsoft.Win32.SafeHandles;

[assembly: AssemblyTitle("Lab Control Kiosk")]
[assembly: AssemblyProduct("Lab Control Kiosk")]

class KioskService : ServiceBase
{
    const int LongestLog = 1000000;
    // Only SYSTEM and administrators may open this folder. The setup makes it.
    static readonly string Folder = Path.Combine(Environment.GetEnvironmentVariable("ProgramData"), @"LabControlStudentAgent\private");
    static readonly object Writing = new object();
    readonly ManualResetEvent stop = new ManualResetEvent(false);
    Thread worker;

    static void Main() { Run(new KioskService()); }

    // No AutoLog: it would leave an entry in the registry after the removal.
    KioskService() { ServiceName = "LabControlKiosk"; CanShutdown = true; AutoLog = false; }

    protected override void OnStart(string[] args)
    {
        worker = new Thread(KeepRunning) { IsBackground = true };
        worker.Start();
    }

    protected override void OnStop() { stop.Set(); worker.Join(10000); }

    protected override void OnShutdown() { OnStop(); }

    void KeepRunning()
    {
        do
        {
            try { RunKiosk(); }
            catch (Exception e) { Log("could not start the kiosk: " + e.Message); }
        } while (!stop.WaitOne(3000));
    }

    // Starts the kiosk and returns when it has ended, or ends it when the service stops.
    void RunKiosk()
    {
        // Windows ends everything in the job when its only handle is closed, also when this service is killed.
        IntPtr job = CreateJobObject(IntPtr.Zero, null);
        Must(job != IntPtr.Zero);
        try
        {
            var limits = new ExtendedLimits();
            limits.Basic.LimitFlags = 0x2000;   // JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
            Must(SetInformationJobObject(job, 9, ref limits, Marshal.SizeOf(limits)));   // 9: JobObjectExtendedLimitInformation
            using (var output = new AnonymousPipeServerStream(PipeDirection.In, HandleInheritability.Inheritable))
            {
                ProcessInfo started = Start(job, output);
                using (var ended = new ProcessEnd(started.Process))
                {
                    Log("kiosk started, process " + started.ProcessId);
                    var reader = new Thread(() => CopyToLog(output)) { IsBackground = true };
                    reader.Start();
                    bool byItself = WaitHandle.WaitAny(new WaitHandle[] { ended, stop }) == 0;
                    uint code;
                    GetExitCodeProcess(started.Process, out code);
                    // The program is two processes, a launcher and Java. What is left of them keeps the port, so it goes too.
                    TerminateJobObject(job, 1);
                    reader.Join(5000);
                    Log(byItself ? "kiosk ended with code " + (int)code : "kiosk stopped with the service");
                }
            }
        }
        finally { CloseHandle(job); }
    }

    static ProcessInfo Start(IntPtr job, AnonymousPipeServerStream output)
    {
        var start = new StartupInfo();
        start.Size = Marshal.SizeOf(start);
        start.Flags = 0x100;   // STARTF_USESTDHANDLES
        start.Output = start.Error = output.ClientSafePipeHandle.DangerousGetHandle();
        var command = new StringBuilder("\"" + Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "LabControlStudentAgent.exe") + "\" --service");
        ProcessInfo started;
        // CREATE_NO_WINDOW and CREATE_SUSPENDED: it is in the job before it can start anything itself.
        Must(CreateProcessW(null, command, IntPtr.Zero, IntPtr.Zero, true, 0x08000000 | 0x4, IntPtr.Zero, Folder, ref start, out started));
        output.DisposeLocalCopyOfClientHandle();
        try
        {
            Must(AssignProcessToJobObject(job, started.Process));
            Must(ResumeThread(started.Thread) != uint.MaxValue);
        }
        catch { TerminateProcess(started.Process, 1); CloseHandle(started.Process); throw; }
        finally { CloseHandle(started.Thread); }
        return started;
    }

    // Always reads on, or the kiosk would wait for a full pipe.
    static void CopyToLog(Stream output)
    {
        var data = new byte[4096];
        try { for (int n; (n = output.Read(data, 0, data.Length)) > 0;) Write(data, n); }
        catch (IOException) { }
        catch (ObjectDisposedException) { }
    }

    static void Log(string text)
    {
        byte[] line = Encoding.UTF8.GetBytes(DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss") + " service: " + text + "\r\n");
        Write(line, line.Length);
    }

    static void Write(byte[] data, int length)
    {
        try
        {
            lock (Writing)
            {
                string log = Path.Combine(Folder, "service.log");
                bool full = File.Exists(log) && new FileInfo(log).Length > LongestLog;
                using (var file = new FileStream(log, full ? FileMode.Create : FileMode.Append, FileAccess.Write, FileShare.ReadWrite)) file.Write(data, 0, length);
            }
        }
        catch (IOException) { }   // a full disk must not stop the kiosk
        catch (UnauthorizedAccessException) { }
    }

    static void Must(bool worked) { if (!worked) throw new Win32Exception(); }

    sealed class ProcessEnd : WaitHandle
    {
        public ProcessEnd(IntPtr process) { SafeWaitHandle = new SafeWaitHandle(process, true); }
    }

    [StructLayout(LayoutKind.Sequential)]
    struct BasicLimits
    {
        public long ProcessTime, JobTime;
        public uint LimitFlags;
        public UIntPtr SmallestWorkingSet, LargestWorkingSet;
        public uint ActiveProcesses;
        public UIntPtr Affinity;
        public uint PriorityClass, SchedulingClass;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct ExtendedLimits
    {
        public BasicLimits Basic;
        public ulong Reads, Writes, Others, ReadBytes, WriteBytes, OtherBytes;
        public UIntPtr ProcessMemory, JobMemory, PeakProcessMemory, PeakJobMemory;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct StartupInfo
    {
        public int Size;
        public IntPtr Reserved, Desktop, Title;
        public int X, Y, Width, Height, WidthChars, HeightChars, Fill, Flags;
        public short ShowWindow, ReservedSize;
        public IntPtr ReservedData, Input, Output, Error;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct ProcessInfo
    {
        public IntPtr Process, Thread;
        public int ProcessId, ThreadId;
    }

    [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    static extern IntPtr CreateJobObject(IntPtr security, string name);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool SetInformationJobObject(IntPtr job, int kind, ref ExtendedLimits limits, int size);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool TerminateJobObject(IntPtr job, uint code);
    [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode, ExactSpelling = true)]
    static extern bool CreateProcessW(string program, StringBuilder command, IntPtr processSecurity, IntPtr threadSecurity,
        bool inherit, uint flags, IntPtr environment, string folder, ref StartupInfo start, out ProcessInfo started);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern uint ResumeThread(IntPtr thread);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool TerminateProcess(IntPtr process, uint code);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool GetExitCodeProcess(IntPtr process, out uint code);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool CloseHandle(IntPtr handle);
}
