# One-shot: make the usbmmidd virtual monitor come up at 800x480.
# Pure ASCII only -- PowerShell 5.1 run via -File silently fails to parse CJK comments.
#
#   powershell -NoProfile -ExecutionPolicy Bypass -File setup.ps1
#
# Requires Administrator. Idempotent: safe to run again after a reboot.

$ErrorActionPreference = 'Continue'
$log = Join-Path $PSScriptRoot 'setup.log'

function Log([string]$m) {
    $line = ('{0}  {1}' -f (Get-Date -Format 'HH:mm:ss'), $m)
    Write-Output $line
    Add-Content -Path $log -Value $line -Encoding ASCII
}

Set-Content -Path $log -Value ('==== start ' + (Get-Date) + ' ====') -Encoding ASCII

$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$principal = New-Object Security.Principal.WindowsPrincipal($identity)
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    Log 'ERROR: must run as Administrator'
    exit 1
}

# --- locate the driver package ---
$pkg = $null
foreach ($cand in @('C:\usbmmidd\usbmmidd_v2', 'C:\usbmmidd')) {
    if (Test-Path (Join-Path $cand 'deviceinstaller64.exe')) { $pkg = $cand; break }
}
if (-not $pkg) {
    Log 'ERROR: deviceinstaller64.exe not found. Download usbmmidd_v2 first.'
    Log '       https://www.amyuni.com/downloads/usbmmidd_v2.zip'
    exit 1
}
Set-Location $pkg
Log ('driver package: ' + $pkg)

# --- 1. resolution list. NOTE: the INF AddReg overwrites this key during
#         install, so it must be written AFTER the driver is installed. ---
$reg = 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\WUDF\Services\usbmmIdd\Parameters\Monitors'
New-Item -Path $reg -Force | Out-Null
foreach ($i in 0..9) {
    Remove-ItemProperty -Path $reg -Name ([string]$i) -ErrorAction SilentlyContinue
}
$panel = '800,480'
$resolutions = @($panel, '1024,480', '1024,768', '1280,720', '1360,768', '1920,1080')
for ($i = 0; $i -lt $resolutions.Count; $i++) {
    New-ItemProperty -Path $reg -Name ([string]$i) -Value $resolutions[$i] `
        -PropertyType String -Force | Out-Null
}
(Get-Item $reg).SetValue('', $panel)
Log ('resolution list written, default ' + $panel)

# --- 2. make sure the driver is installed ---
$installed = (& "$pkg\deviceinstaller64.exe" find usbmmidd 2>&1) -join ' '
if ($LASTEXITCODE -ne 0) {
    Log 'driver not installed yet, installing ...'
    $out = & "$pkg\deviceinstaller64.exe" install usbmmidd.inf usbmmidd 2>&1
    $out | ForEach-Object { Log ('  | ' + $_) }
} else {
    Log 'driver already installed'
}

# --- 3. restart the virtual monitor so it re-reads Parameters\Monitors ---
Log 'enableidd 0 ...'
$out = & "$pkg\deviceinstaller64.exe" enableidd 0 2>&1
$out | ForEach-Object { Log ('  | ' + $_) }
Start-Sleep -Seconds 3

Log 'enableidd 1 ...'
$out = & "$pkg\deviceinstaller64.exe" enableidd 1 2>&1
$out | ForEach-Object { Log ('  | ' + $_) }
Start-Sleep -Seconds 5

Start-Process -FilePath "$env:SystemRoot\System32\DisplaySwitch.exe" -ArgumentList '/extend'
Start-Sleep -Seconds 4

# --- 4. force 800x480. Windows remembers the last mode and will NOT pick the
#         new default on its own, so ChangeDisplaySettingsEx is required. ---
Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public class DevModeHelper {
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Ansi)]
    public struct DEVMODE {
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string dmDeviceName;
        public short dmSpecVersion; public short dmDriverVersion;
        public short dmSize; public short dmDriverExtra;
        public int dmFields;
        public int dmPositionX; public int dmPositionY;
        public int dmDisplayOrientation; public int dmDisplayFixedOutput;
        public short dmColor; public short dmDuplex;
        public short dmYResolution; public short dmTTOption; public short dmCollate;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string dmFormName;
        public short dmLogPixels;
        public int dmBitsPerPel; public int dmPelsWidth; public int dmPelsHeight;
        public int dmDisplayFlags; public int dmDisplayFrequency;
        public int dmICMMethod; public int dmICMIntent;
        public int dmMediaType; public int dmDitherType;
        public int dmReserved1; public int dmReserved2;
        public int dmPanningWidth; public int dmPanningHeight;
    }
    [DllImport("user32.dll", CharSet = CharSet.Ansi)]
    public static extern bool EnumDisplaySettings(string d, int n, ref DEVMODE m);
    [DllImport("user32.dll", CharSet = CharSet.Ansi)]
    public static extern int ChangeDisplaySettingsEx(string d, ref DEVMODE m,
        IntPtr h, int flags, IntPtr l);
}
"@

# find the display that is not the primary and is 800x480-capable
Add-Type -AssemblyName System.Windows.Forms
$target = $null
foreach ($s in [System.Windows.Forms.Screen]::AllScreens) {
    if (-not $s.Primary) { $target = $s.DeviceName }
}
if (-not $target) {
    Log 'ERROR: no secondary display found'
    exit 1
}
Log ('secondary display: ' + $target)

$dm = New-Object DevModeHelper+DEVMODE
$dm.dmSize = [Runtime.InteropServices.Marshal]::SizeOf($dm)
[DevModeHelper]::EnumDisplaySettings($target, -1, [ref]$dm) | Out-Null
Log ('current: {0}x{1}' -f $dm.dmPelsWidth, $dm.dmPelsHeight)
if ($dm.dmPelsWidth -ne 800 -or $dm.dmPelsHeight -ne 480) {
    $dm.dmPelsWidth = 800
    $dm.dmPelsHeight = 480
    $dm.dmFields = $dm.dmFields -bor 0x80000 -bor 0x100000
    $r = [DevModeHelper]::ChangeDisplaySettingsEx($target, [ref]$dm, [IntPtr]::Zero, 0x1, [IntPtr]::Zero)
    Log ('change result: ' + $r)
}

Start-Sleep -Seconds 2
foreach ($s in [System.Windows.Forms.Screen]::AllScreens) {
    Log ('  {0}  {1}x{2}  at ({3},{4}){5}' -f $s.DeviceName, $s.Bounds.Width, `
        $s.Bounds.Height, $s.Bounds.X, $s.Bounds.Y, $(if ($s.Primary) {' [primary]'} else {''}))
}
Log 'done. Point the app at this PC and switch to Second Display mode.'
