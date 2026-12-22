param(
    [string]$Adb = 'G:\L2HC\work\tools\android-sdk\platform-tools\adb.exe',
    [string]$Extract = 'G:\DB\huawei-spatial-audio\extract',
    [string]$Stage = "G:\DB\CodecInjector\dist\hvs-assets"
)
# 作者：极昼D
# 把 HVS 1.5 运行资产整理到 staging，并推到 /data/misc/bluetooth。
$ErrorActionPreference = 'Stop'
# 必须使用经 repair_hvs_elf.py 修复过的库：修复了 section header，并把被破坏的
# g_radix16Len256BackwardTwiddlesFloat32（0xab20）补全为前向表 0xa3a0 的共轭。
$lib = 'G:\DB\huawei-spatial-audio\deploy\hvs\libaudio_hvs_1_5.so'
if (-not (Test-Path -LiteralPath $lib)) {
    throw "missing repaired HVS lib $lib; run: python G:\DB\huawei-spatial-audio\tools\repair_hvs_elf.py <odm lib64.so> $lib"
}
$hrtf = Join-Path $Extract 'aam-cloud-resource\03_extracted\hrtfConfig.bin'
$reverb = Join-Path $Extract 'aam-cloud-resource\03_extracted\reverbConfig.bin'
$blobs = Join-Path $Extract 'hvs_blobs'
foreach ($f in @($lib, $hrtf, $reverb)) { if (-not (Test-Path -LiteralPath $f)) { throw "missing $f" } }
if (-not (Test-Path -LiteralPath $blobs)) { throw "missing $blobs" }
New-Item -ItemType Directory -Force -Path $Stage, (Join-Path $Stage 'hvs') | Out-Null
Copy-Item -LiteralPath $lib -Destination (Join-Path $Stage 'libaudio_hvs_1_5.so') -Force
Copy-Item -LiteralPath $hrtf -Destination (Join-Path $Stage 'hvs\hrtfConfig.bin') -Force
Copy-Item -LiteralPath $reverb -Destination (Join-Path $Stage 'hvs\reverbConfig.bin') -Force
$rooms = Get-ChildItem -LiteralPath $blobs -Filter 'room_*.bin' | Sort-Object Name
$n = 0
foreach ($r in $rooms) {
    if ($r.Name -match '^room_(\d\d)_') {
        $idx = $Matches[1]
        Copy-Item -LiteralPath $r.FullName -Destination (Join-Path $Stage "hvs\room_$idx.bin") -Force
        $n++
    }
}
if ($n -ne 25) { throw "expected 25 room blobs, got $n" }
Write-Host "[hvs] staged 25 rooms + hrtf + reverb + lib in $Stage"
& $Adb root | Out-Null
& $Adb shell 'mkdir -p /data/misc/bluetooth/hvs'
& $Adb push (Join-Path $Stage 'libaudio_hvs_1_5.so') '/data/misc/bluetooth/libaudio_hvs_1_5.so'
Get-ChildItem -LiteralPath (Join-Path $Stage 'hvs') -File | ForEach-Object {
    & $Adb push $_.FullName "/data/misc/bluetooth/hvs/$($_.Name)" | Out-Null
}
& $Adb shell 'chown -R bluetooth:bluetooth /data/misc/bluetooth/hvs /data/misc/bluetooth/libaudio_hvs_1_5.so; chmod 755 /data/misc/bluetooth/hvs; chmod 644 /data/misc/bluetooth/hvs/* /data/misc/bluetooth/libaudio_hvs_1_5.so; restorecon -RF /data/misc/bluetooth/hvs /data/misc/bluetooth/libaudio_hvs_1_5.so; ls -lZ /data/misc/bluetooth/hvs | head'
Write-Host '[hvs] pushed to /data/misc/bluetooth'