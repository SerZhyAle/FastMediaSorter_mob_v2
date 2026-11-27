#requires -Version 7.0
<#
.SYNOPSIS
    Start a child process that inherits none of the pipes this process happens to hold (S4900).

.DESCRIPTION
    A Gradle daemon outlives the build that started it. Whatever inheritable handle reached the
    Gradle client reaches the daemon too, and a pipe it holds never delivers end of stream, so the
    caller reading that pipe waits for as long as the daemon lives. Measured 2026-11-24: a closure
    sat 19 minutes joining a detekt job whose verdict had been cached long before, and the join
    returned the moment the daemon was killed.

    Redirecting the client's streams to files is not enough. CreateProcess with handle inheritance on
    copies EVERY inheritable handle of the parent, not only the three standard ones, and .NET turns
    inheritance on for the spawn. Two sets of pipes travel that way: this process's own stdout and
    stderr, and spare copies of its ancestors' pipes (an agent's tool call, an outer capture) that it
    inherited itself. S2412 closes the first set for a.ps1; the second set is why this function
    withholds every inheritable handle instead of the standard two.

    The handles a redirected spawn needs are created inside the spawn call, after the withholding, so
    they are inherited as before. stdin is left alone: it is not redirected, and a non-inheritable
    stdin handle would reach the child invalid.

    The inherit flag is process-wide. Do not call this while another thread of the same process is
    starting a child of its own.

    Dot-source it; it defines a function and never exits. No Set-StrictMode, so it imposes nothing on
    the consumer's scope.

.PARAMETER Spawn
    Script block that starts the child process. Its output is returned unchanged. It runs only the
    start: anything it would do after the child exists belongs outside it.

.EXAMPLE
    $proc = Invoke-WithoutHandleInheritance -Spawn { Start-Process @startArgs }

.NOTES
    Exit codes: none - this file defines a function and returns nothing. On platforms other than
    Windows the block runs unchanged.
#>

function Invoke-WithoutHandleInheritance {
    param([Parameter(Mandatory)][scriptblock]$Spawn)

    if (-not $IsWindows) { return & $Spawn }

    if (-not ('Fms.SpawnHandles' -as [type])) {
        Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;

namespace Fms
{
    public static class SpawnHandles
    {
        private const uint InheritFlag = 1;
        private const int StdInput = -10;
        // Handle values are multiples of four handed out from the bottom of the table, so this range
        // holds 65 536 open handles - far past what a build script owns - and scans in milliseconds.
        private const long ScanLimit = 0x40000;

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern IntPtr GetStdHandle(int nStdHandle);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool GetHandleInformation(IntPtr hObject, out uint flags);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool SetHandleInformation(IntPtr hObject, uint mask, uint flags);

        public static IntPtr[] Withhold()
        {
            IntPtr stdin = GetStdHandle(StdInput);
            var withheld = new List<IntPtr>();
            for (long value = 4; value < ScanLimit; value += 4)
            {
                var handle = new IntPtr(value);
                uint flags;
                if (handle == stdin || !GetHandleInformation(handle, out flags) || (flags & InheritFlag) == 0)
                {
                    continue;
                }
                if (SetHandleInformation(handle, InheritFlag, 0))
                {
                    withheld.Add(handle);
                }
            }
            return withheld.ToArray();
        }

        public static void Restore(IntPtr[] handles)
        {
            foreach (var handle in handles)
            {
                SetHandleInformation(handle, InheritFlag, InheritFlag);
            }
        }
    }
}
'@
    }

    $withheld = [Fms.SpawnHandles]::Withhold()
    try {
        return & $Spawn
    }
    finally {
        [Fms.SpawnHandles]::Restore($withheld)
    }
}
