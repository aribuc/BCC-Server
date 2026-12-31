# Probiert das fertige Setup auf einem echten Windows aus, so wie jemand es anklickt: altes Setup installieren, mit dem neuen
# aktualisieren, Programm starten, mit Fotos benutzen, wieder entfernen. Legt Bildschirmfotos ab. Nur für einen Wegwerf-Rechner gedacht
# (GitHub), denn es entfernt MediaSorter am Ende.
# Die Datei beginnt mit einem BOM: Ohne liest Windows PowerShell die Umlaute falsch.
param([string]$Alt, [string]$Neu, [string]$Version, [string]$Bilder)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes, System.Windows.Forms, System.Drawing
$A = [System.Windows.Automation.AutomationElement]; $K = [System.Windows.Automation.ControlType]
New-Item -ItemType Directory -Force $Bilder | Out-Null

function Warte([string]$Was, [scriptblock]$Bis, [int]$Sek = 40) {
    $ende = (Get-Date).AddSeconds($Sek)
    while ((Get-Date) -lt $ende) { $x = & $Bis; if ($x) { return $x }; Start-Sleep -Milliseconds 300 }
    Bild 'fehler'; throw "Nicht gefunden: $Was"
}
function Bild([string]$Name) {
    $r = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds
    $b = New-Object System.Drawing.Bitmap $r.Width, $r.Height
    $g = [System.Drawing.Graphics]::FromImage($b); $g.CopyFromScreen($r.Location, [System.Drawing.Point]::Empty, $r.Size); $g.Dispose()
    $b.Save((Join-Path $Bilder "$Name.png")); $b.Dispose()
}
function Fenster([int]$Id) {
    Warte "Fenster von $Id" { $A::RootElement.FindFirst('Children', (New-Object System.Windows.Automation.PropertyCondition($A::ProcessIdProperty, $Id))) }
}
function Klick($Fenster, [string]$Name, [int]$Sek = 40) {
    $wie = New-Object System.Windows.Automation.AndCondition(
        (New-Object System.Windows.Automation.PropertyCondition($A::NameProperty, $Name)),
        (New-Object System.Windows.Automation.PropertyCondition($A::ControlTypeProperty, $K::Button)))
    $e = Warte "Knopf $Name" { $Fenster.FindFirst('Descendants', $wie) } $Sek
    Start-Sleep -Milliseconds 500
    $e.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern).Invoke()
}
function Installiert { (Get-ItemProperty 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\MediaSorter' -ErrorAction SilentlyContinue).DisplayVersion }
$ordner = "$env:LOCALAPPDATA\Programs\MediaSorter"

# 1. altes Setup
$p = Start-Process $Alt -PassThru; $f = Fenster $p.Id
Klick $f 'Installieren'; Klick $f 'Nein, danke' 120; Klick $f 'Schließen'; $p.WaitForExit(20000) | Out-Null
"alt installiert: $(Installiert)"

# 2. mit dem neuen aktualisieren und starten
$p = Start-Process $Neu -PassThru; $f = Fenster $p.Id; Start-Sleep 2; Bild 'setup-1'
Klick $f 'Aktualisieren'; $null = Warte 'Frage nach BCC-Sync' { $f.FindFirst('Descendants', (New-Object System.Windows.Automation.PropertyCondition($A::NameProperty, 'Nein, danke'))) } 120
Bild 'setup-2'; Klick $f 'Nein, danke'; Start-Sleep 2; Bild 'setup-3'; Klick $f 'MediaSorter starten'; $p.WaitForExit(20000) | Out-Null
if ((Installiert) -ne $Version) { throw "In Windows steht Version $(Installiert) statt $Version" }
"neu installiert: $(Installiert)"
$m = Warte 'laufendes Programm' { Get-Process MediaSorter -ErrorAction SilentlyContinue | Select-Object -First 1 }
$f = Fenster $m.Id; Start-Sleep 8; Bild 'programm'; $m.Refresh()
if ($m.HasExited) { throw 'MediaSorter hat sich beendet' }
"Programm läuft: $($m.MainWindowTitle), $([int]($m.WorkingSet64/1MB)) MB"
$m.CloseMainWindow() | Out-Null; if (-not $m.WaitForExit(15000)) { throw 'MediaSorter schließt sich nicht' }

# 3. mit echten Dateien: Ordner öffnen, Foto ansehen, bearbeiten und speichern, löschen
Add-Type -Name U -Namespace W -MemberDefinition @'
[DllImport("user32.dll")] public static extern bool SetCursorPos(int x, int y);
[DllImport("user32.dll")] public static extern void mouse_event(uint f, uint x, uint y, uint d, int e);
[DllImport("user32.dll")] public static extern bool ClientToScreen(IntPtr h, ref System.Drawing.Point p);
'@ -ReferencedAssemblies System.Drawing
function Maus([int]$X, [int]$Y) {
    $o = New-Object System.Drawing.Point 0, 0; $null = [W.U]::ClientToScreen($m.MainWindowHandle, [ref]$o)
    $null = [W.U]::SetCursorPos($o.X + $X, $o.Y + $Y); Start-Sleep -Milliseconds 200
    [W.U]::mouse_event(2, 0, 0, 0, 0); Start-Sleep -Milliseconds 60; [W.U]::mouse_event(4, 0, 0, 0, 0)
}
function Taste([string]$T, [int]$Sek = 2) { [System.Windows.Forms.SendKeys]::SendWait($T); Start-Sleep $Sek }
$fotos = "$env:USERPROFILE\Pictures\Urlaub in Österreich"; New-Item -ItemType Directory -Force $fotos | Out-Null
$farben = 'SteelBlue', 'Orange', 'SeaGreen', 'Crimson'
function Foto([string]$Pfad, [string]$Text, [string]$Farbe, [datetime]$Datum, [int]$W = 4000, [int]$H = 3000) {
    $b = New-Object System.Drawing.Bitmap $W, $H; $g = [System.Drawing.Graphics]::FromImage($b)
    $v = New-Object System.Drawing.Drawing2D.LinearGradientBrush (New-Object System.Drawing.Point 0, 0), (New-Object System.Drawing.Point $W, $H), ([System.Drawing.Color]::FromName($Farbe)), ([System.Drawing.Color]::White)
    $g.FillRectangle($v, 0, 0, $W, $H)
    $g.DrawString($Text, (New-Object System.Drawing.Font 'Segoe UI', 300), [System.Drawing.Brushes]::Black, 300, 300); $g.Dispose()
    $b.Save($Pfad, [System.Drawing.Imaging.ImageFormat]::Jpeg); $b.Dispose()
    (Get-Item $Pfad).LastWriteTime = $Datum
}
foreach ($i in 0..3) {
    $w, $h = if ($i -eq 1) { 3000, 4000 } else { 4000, 3000 }
    Foto "$fotos\Größe & Übung $($i + 1).jpg" "Foto $($i + 1)" ($farben[$i]) ((Get-Date '2026-08-20 12:00').AddDays(-$i)) $w $h
}
$m = Start-Process "$ordner\MediaSorter.exe" "`"$fotos`"" -PassThru; $null = Fenster $m.Id; Start-Sleep 8; $m.Refresh(); Bild 'fotos'
Maus 420 230; Start-Sleep 3; Bild 'foto'
Taste 'e' 3; Bild 'editor'
Taste '^r'; Taste '^s' 4; Bild 'gespeichert'
Taste '{DELETE}'; Bild 'loeschen'; Taste '{ENTER}' 4; Bild 'geloescht'
Get-ChildItem $fotos | ForEach-Object { "  $($_.Name) $($_.Length)" }
$da = @(Get-ChildItem $fotos -Filter *.jpg).Count
if ($m.HasExited) { throw 'MediaSorter hat sich beim Benutzen beendet' }
$korb = @((New-Object -ComObject Shell.Application).Namespace(10).Items() | Where-Object { $_.Name -like 'Größe & Übung*' }).Count
if ($da -ne 3 -or $korb -lt 1) { throw "Löschen: noch $da Fotos im Ordner, $korb im Papierkorb" }
"Fotos geöffnet, eins bearbeitet und gelöscht: $da übrig, im Papierkorb $korb, $([int]($m.WorkingSet64/1MB)) MB"
$m.CloseMainWindow() | Out-Null; if (-not $m.WaitForExit(15000)) { throw 'MediaSorter schließt sich nicht' }

# 4. Netzlaufwerk: Dort hat Windows keinen Papierkorb. Das muss dastehen, und nach dem Ja fragt Windows nicht noch einmal.
$karte = "$env:SystemDrive\Karte"; New-Item -ItemType Directory -Force $karte | Out-Null
$netz = "\\localhost\" + $karte.Replace(':', '$')
foreach ($i in 1..3) { Foto "$karte\Netzfoto $i.jpg" "Netz $i" 'Plum' ((Get-Date '2026-09-20 12:00').AddDays(-$i)) }
if (Test-Path $netz) {
    $m = Start-Process "$ordner\MediaSorter.exe" "`"$netz`"" -PassThru; $null = Fenster $m.Id; Start-Sleep 8; $m.Refresh(); Bild 'netz-fotos'
    Maus 420 230; Start-Sleep 3
    Taste '{DELETE}'; Bild 'netz-frage'; Taste '{ENTER}' 4; Bild 'netz-geloescht'
    $da = @(Get-ChildItem $karte -Filter *.jpg).Count
    $korb = @((New-Object -ComObject Shell.Application).Namespace(10).Items() | Where-Object { $_.Name -like 'Netzfoto*' }).Count
    if ($da -ne 2) { throw "Netzlaufwerk: noch $da Fotos da" }
    "Netzlaufwerk: ein Foto nach der Frage gelöscht, $da übrig, im Papierkorb $korb"
    $m.CloseMainWindow() | Out-Null; if (-not $m.WaitForExit(15000)) { throw 'MediaSorter schließt sich nicht' }
} else { "Netzlaufwerk nicht ausprobiert: $netz ist hier nicht erreichbar" }

# 5. entfernen
$p = Start-Process "$ordner\Deinstallieren.exe" '--uninstall' -PassThru; Start-Sleep 3
$q = Get-Process | Where-Object { $_.MainWindowTitle -like '*MediaSorter*' } | Select-Object -First 1
$f = Fenster $q.Id; Bild 'entfernen'; Klick $f 'Entfernen'; Start-Sleep 5; Klick $f 'Schließen'; Start-Sleep 6
if ((Installiert) -or (Test-Path "$ordner\MediaSorter.exe")) { throw 'Nach dem Entfernen ist noch etwas da' }
'entfernt, alles in Ordnung'
