using System;
using System.Diagnostics;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text;
using System.Windows.Automation;

internal static class SelectionReader
{
    [DllImport("user32.dll")]
    private static extern IntPtr GetForegroundWindow();

    [DllImport("user32.dll")]
    private static extern uint GetWindowThreadProcessId(IntPtr window, out int processId);

    private delegate bool ChildWindowCallback(IntPtr window, IntPtr parameter);

    [DllImport("user32.dll")]
    private static extern bool EnumChildWindows(IntPtr window, ChildWindowCallback callback, IntPtr parameter);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetClassName(IntPtr window, StringBuilder name, int length);

    [DllImport("oleacc.dll")]
    private static extern int AccessibleObjectFromWindow(IntPtr window, uint id, ref Guid iid,
        [MarshalAs(UnmanagedType.IDispatch)] out object automation);

    [STAThread]
    private static void Main()
    {
        try
        {
            IntPtr window = GetForegroundWindow();
            if (window == IntPtr.Zero) return;
            int pid;
            GetWindowThreadProcessId(window, out pid);
            string name;
            using (var process = Process.GetProcessById(pid))
            {
                name = process.ProcessName.ToUpperInvariant();
            }

            if (name == "WINWORD")
            {
                string selection = ReadWordSelection(window);
                if (!String.IsNullOrWhiteSpace(selection) && GetForegroundWindow() == window)
                {
                    Write(selection.Trim());
                    return;
                }
            }

            AutomationElement element = AutomationElement.FocusedElement;
            for (int i = 0; element != null && i < 8; i++)
            {
                if (element.Current.ProcessId != pid) return;
                object pattern;
                if (element.TryGetCurrentPattern(TextPattern.Pattern, out pattern))
                {
                    var result = new StringBuilder();
                    foreach (var range in ((TextPattern)pattern).GetSelection())
                    {
                        string text = range.GetText(100001 - result.Length);
                        if (!String.IsNullOrWhiteSpace(text))
                        {
                            if (result.Length != 0) result.AppendLine();
                            result.Append(text.Trim());
                        }
                        if (result.Length > 100000) return;
                    }
                    if (result.Length > 0 && GetForegroundWindow() == window)
                    {
                        Write(result.ToString());
                        return;
                    }
                }
                element = TreeWalker.RawViewWalker.GetParent(element);
            }
        }
        catch (Exception)
        {
            // An unavailable provider lets QTranslate try its normal clipboard path.
        }
    }

    private static string ReadWordSelection(IntPtr window)
    {
        // Word exposes its document window through the native accessibility object model.
        IntPtr documentWindow = IntPtr.Zero;
        EnumChildWindows(window, delegate(IntPtr child, IntPtr ignored)
        {
            var className = new StringBuilder(32);
            GetClassName(child, className, className.Capacity);
            if (className.ToString() != "_WwG") return true;
            documentWindow = child;
            return false;
        }, IntPtr.Zero);
        if (documentWindow == IntPtr.Zero) return null;

        var dispatch = new Guid("00020400-0000-0000-C000-000000000046");
        object native;
        if (AccessibleObjectFromWindow(documentWindow, unchecked((uint)-16), ref dispatch, out native) != 0 ||
            native == null) return null;
        try
        {
            object selection = ReadProperty(native, "Selection");
            if (selection == null) return null;
            // A collapsed Word Selection can return the following character as its Text.
            int start = Convert.ToInt32(ReadProperty(selection, "Start"));
            int end = Convert.ToInt32(ReadProperty(selection, "End"));
            return end > start && end - start <= 100000 ? ReadProperty(selection, "Text") as string : null;
        }
        catch (COMException) { return null; }
        catch (TargetInvocationException) { return null; }
    }

    private static object ReadProperty(object target, string name)
    {
        return target.GetType().InvokeMember(name, BindingFlags.GetProperty, null, target, null);
    }

    private static void Write(string selection)
    {
        byte[] bytes = Encoding.UTF8.GetBytes(selection);
        using (var output = Console.OpenStandardOutput())
            output.Write(bytes, 0, bytes.Length);
    }
}
