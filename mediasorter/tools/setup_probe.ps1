# Tries the finished setup on a real Windows the way somebody clicks through it: install the old setup, update with the new one,
# start the program, use it with photos, remove it again. Takes screenshots. Only meant for a throw-away computer
# (GitHub), because it removes MediaSorter at the end.
# The file starts with a BOM: without it Windows PowerShell reads the umlauts wrong.
param([string]$Old, [string]$New, [string]$Version, [string]$Pictures)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes, System.Windows.Forms, System.Drawing
$A = [System.Windows.Automation.AutomationElement]; $K = [System.Windows.Automation.ControlType]
New-Item -ItemType Directory -Force $Pictures | Out-Null

function WaitFor([string]$What, [scriptblock]$Until, [int]$Sec = 40) {
    $end = (Get-Date).AddSeconds($Sec)
    while ((Get-Date) -lt $end) { $x = & $Until; if ($x) { return $x }; Start-Sleep -Milliseconds 300 }
    Shot 'fail'; throw "Not found: $What"
}
function Shot([string]$Name) {
    $r = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds
    $b = New-Object System.Drawing.Bitmap $r.Width, $r.Height
    $g = [System.Drawing.Graphics]::FromImage($b); $g.CopyFromScreen($r.Location, [System.Drawing.Point]::Empty, $r.Size); $g.Dispose()
    $b.Save((Join-Path $Pictures "$Name.png")); $b.Dispose()
}
function Window([int]$Id) {
    WaitFor "window of $Id" { $A::RootElement.FindFirst('Children', (New-Object System.Windows.Automation.PropertyCondition($A::ProcessIdProperty, $Id))) }
}
function Press($Window, [string]$Name, [int]$Sec = 40) {
    $how = New-Object System.Windows.Automation.AndCondition(
        (New-Object System.Windows.Automation.PropertyCondition($A::NameProperty, $Name)),
        (New-Object System.Windows.Automation.PropertyCondition($A::ControlTypeProperty, $K::Button)))
    $e = WaitFor "button $Name" { $Window.FindFirst('Descendants', $how) } $Sec
    Start-Sleep -Milliseconds 500
    $e.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern).Invoke()
}
function Installed { (Get-ItemProperty 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\MediaSorter' -ErrorAction SilentlyContinue).DisplayVersion }
$folder = "$env:LOCALAPPDATA\Programs\MediaSorter"

# 1. old setup
$p = Start-Process $Old -PassThru; $f = Window $p.Id
Press $f 'Installieren'; Press $f 'Nein, danke' 120; Press $f 'Schließen'; $p.WaitForExit(20000) | Out-Null
"old one installed: $(Installed)"

# 2. update with the new one and start it
$p = Start-Process $New -PassThru; $f = Window $p.Id; Start-Sleep 2; Shot 'setup-1'
Press $f 'Aktualisieren'; $null = WaitFor 'question about BCC-Sync' { $f.FindFirst('Descendants', (New-Object System.Windows.Automation.PropertyCondition($A::NameProperty, 'Nein, danke'))) } 120
Shot 'setup-2'; Press $f 'Nein, danke'; Start-Sleep 2; Shot 'setup-3'; Press $f 'MediaSorter starten'; $p.WaitForExit(20000) | Out-Null
if ((Installed) -ne $Version) { throw "Windows says version $(Installed) instead of $Version" }
"new one installed: $(Installed)"
$m = WaitFor 'running program' { Get-Process MediaSorter -ErrorAction SilentlyContinue | Select-Object -First 1 }
$f = Window $m.Id; Start-Sleep 8; Shot 'program'; $m.Refresh()
if ($m.HasExited) { throw 'MediaSorter has quit' }
"program runs: $($m.MainWindowTitle), $([int]($m.WorkingSet64/1MB)) MB"
$m.CloseMainWindow() | Out-Null; if (-not $m.WaitForExit(15000)) { throw 'MediaSorter does not close' }

# 3. with real files: open a folder, view a photo, edit and save it, delete it
Add-Type -Name U -Namespace W -MemberDefinition @'
[DllImport("user32.dll")] public static extern bool SetCursorPos(int x, int y);
[DllImport("user32.dll")] public static extern void mouse_event(uint f, uint x, uint y, uint d, int e);
[DllImport("user32.dll")] public static extern bool ClientToScreen(IntPtr h, ref System.Drawing.Point p);
'@ -ReferencedAssemblies System.Drawing
function Mouse([int]$X, [int]$Y) {
    $o = New-Object System.Drawing.Point 0, 0; $null = [W.U]::ClientToScreen($m.MainWindowHandle, [ref]$o)
    $null = [W.U]::SetCursorPos($o.X + $X, $o.Y + $Y); Start-Sleep -Milliseconds 200
    [W.U]::mouse_event(2, 0, 0, 0, 0); Start-Sleep -Milliseconds 60; [W.U]::mouse_event(4, 0, 0, 0, 0)
}
function Key([string]$T, [int]$Sec = 2) { [System.Windows.Forms.SendKeys]::SendWait($T); Start-Sleep $Sec }
$photos = "$env:USERPROFILE\Pictures\Urlaub in Österreich"; New-Item -ItemType Directory -Force $photos | Out-Null
$colors = 'SteelBlue', 'Orange', 'SeaGreen', 'Crimson'
function Photo([string]$Path, [string]$Text, [string]$Color, [datetime]$Date, [int]$W = 4000, [int]$H = 3000) {
    $b = New-Object System.Drawing.Bitmap $W, $H; $g = [System.Drawing.Graphics]::FromImage($b)
    $v = New-Object System.Drawing.Drawing2D.LinearGradientBrush (New-Object System.Drawing.Point 0, 0), (New-Object System.Drawing.Point $W, $H), ([System.Drawing.Color]::FromName($Color)), ([System.Drawing.Color]::White)
    $g.FillRectangle($v, 0, 0, $W, $H)
    $g.DrawString($Text, (New-Object System.Drawing.Font 'Segoe UI', 300), [System.Drawing.Brushes]::Black, 300, 300); $g.Dispose()
    $b.Save($Path, [System.Drawing.Imaging.ImageFormat]::Jpeg); $b.Dispose()
    (Get-Item $Path).LastWriteTime = $Date
}
foreach ($i in 0..3) {
    $w, $h = if ($i -eq 1) { 3000, 4000 } else { 4000, 3000 }
    Photo "$photos\Größe & Übung $($i + 1).jpg" "Foto $($i + 1)" ($colors[$i]) ((Get-Date '2026-08-20 12:00').AddDays(-$i)) $w $h
}
$m = Start-Process "$folder\MediaSorter.exe" "`"$photos`"" -PassThru; $null = Window $m.Id; Start-Sleep 8; $m.Refresh(); Shot 'photos'
Mouse 420 230; Start-Sleep 3; Shot 'photo'
Key 'e' 3; Shot 'editor'
Key '^r'; Key '^s' 4; Shot 'saved'
Key '{DELETE}'; Shot 'delete'; Key '{ENTER}' 4; Shot 'deleted'
Get-ChildItem $photos | ForEach-Object { "  $($_.Name) $($_.Length)" }
$left = @(Get-ChildItem $photos -Filter *.jpg).Count
if ($m.HasExited) { throw 'MediaSorter quit while it was used' }
$binned = @((New-Object -ComObject Shell.Application).Namespace(10).Items() | Where-Object { $_.Name -like 'Größe & Übung*' }).Count
if ($left -ne 3 -or $binned -lt 1) { throw "Deleting: still $left photos in the folder, $binned in the bin" }
"Opened photos, edited and deleted one: $left left, $binned in the bin, $([int]($m.WorkingSet64/1MB)) MB"
$m.CloseMainWindow() | Out-Null; if (-not $m.WaitForExit(15000)) { throw 'MediaSorter does not close' }

# 4. network drive: Windows has no bin there. It has to say so, and after the yes Windows does not ask again.
$share = "$env:SystemDrive\Karte"; New-Item -ItemType Directory -Force $share | Out-Null
$net = "\\localhost\" + $share.Replace(':', '$')
foreach ($i in 1..3) { Photo "$share\Netzfoto $i.jpg" "Netz $i" 'Plum' ((Get-Date '2026-09-20 12:00').AddDays(-$i)) }
if (Test-Path $net) {
    $m = Start-Process "$folder\MediaSorter.exe" "`"$net`"" -PassThru; $null = Window $m.Id; Start-Sleep 8; $m.Refresh(); Shot 'net-photos'
    Mouse 420 230; Start-Sleep 3
    Key '{DELETE}'; Shot 'net-question'; Key '{ENTER}' 4; Shot 'net-deleted'
    $left = @(Get-ChildItem $share -Filter *.jpg).Count
    $binned = @((New-Object -ComObject Shell.Application).Namespace(10).Items() | Where-Object { $_.Name -like 'Netzfoto*' }).Count
    if ($left -ne 2) { throw "Network drive: still $left photos there" }
    "Network drive: one photo deleted after the question, $left left, $binned in the bin"
    $m.CloseMainWindow() | Out-Null; if (-not $m.WaitForExit(15000)) { throw 'MediaSorter does not close' }
} else { "Network drive not tried: $net cannot be reached here" }

# 5. remove
$p = Start-Process "$folder\Deinstallieren.exe" '--uninstall' -PassThru; Start-Sleep 3
$q = Get-Process | Where-Object { $_.MainWindowTitle -like '*MediaSorter*' } | Select-Object -First 1
$f = Window $q.Id; Shot 'remove'; Press $f 'Entfernen'; Start-Sleep 5; Press $f 'Schließen'; Start-Sleep 6
if ((Installed) -or (Test-Path "$folder\MediaSorter.exe")) { throw 'Something is left after removing it' }
'removed, everything all right'
