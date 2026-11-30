# 發佈新版本到 github.com/win81134679-dot/ladder-0050 的 Releases（兩個平台的自動更新都讀它）。
# 用法：powershell -ExecutionPolicy Bypass -File tools\publish-release.ps1 -Version 0.2.0 -Notes release-notes\0.2.0.json [-Publish] [-SkipBuild] [-Rehearse]
#   不加 -Publish：檢查版本號 → 編手機與手錶的 release APK、Windows 安裝檔 → 產生並簽 update.json → 用程式內建公鑰驗一次 → 列出要上傳的五個檔。不碰 GitHub。
#   加 -Publish：再 gh release create v<版本>，成功後記到 release-notes\released.tsv，並把 GitHub 上第 4 舊以後的 release（連 tag）刪掉。所有已安裝的手機與電腦都會收到這個更新，發之前先確認。
#   -SkipBuild：沿用 dist\<版本>\ 裡已經編好的 APK 與安裝檔，只重產 update.json 與簽章。
#   -Rehearse：彩排，用已經發佈過的版本號也能跑整套建置與自驗；產出放 dist\<版本>-rehearse\，不清舊版、不能跟 -Publish 一起用。
#     dist\<版本>\ 是已發佈那版的原檔，彩排不能蓋掉它。
# 產出放 dist\<版本>\Android\（手機 APK）、Wear\（手錶 APK）、Windows\（安裝檔）、更新簽章\（update.json、update.sig、release-body.md）。
# 手錶 APK 這一版還不進 update.json（手錶不自動更新，見 docs\手錶.md〈發版〉），大小與 SHA-256 只記在 release-body.md。
# dist\ 只留版本最新的 3 個資料夾，更舊的與 dist\ 根目錄散放的舊檔每次跑完都清掉（使用者 2026-11-30：「以後只留近3個版本並分類好資料夾」）。
# notes JSON：{"zh-TW": "…"}。
[CmdletBinding()]
param(
  [Parameter(Mandatory = $true)][string]$Version,
  [Parameter(Mandatory = $true)][string]$Notes,
  [switch]$Publish,
  [switch]$SkipBuild,
  [switch]$Rehearse
)
$ErrorActionPreference = 'Stop'
if ($Rehearse -and $Publish) { throw '-Rehearse 是彩排，不能跟 -Publish 一起用' }
# 外部指令的進度印在 stderr；被轉向時 PS 5.1 會當成錯誤，在這裡面只看結束碼
function Invoke-Native([scriptblock]$Command) { $ErrorActionPreference = 'Continue'; & $Command }
$root = Split-Path -Parent $PSScriptRoot
$desktop = Join-Path $root 'desktop'
$android = Join-Path $root 'android'
$dist = Join-Path $root 'dist'
$repo = 'win81134679-dot/ladder-0050'

if ($Version -notmatch '^\d+\.\d+\.\d+$') { throw "-Version 要寫成 x.y.z（不帶 v）：$Version" }
$key = Join-Path $root 'keys\update-signing.key'
if (-not (Test-Path -LiteralPath $key)) { throw "找不到發行私鑰 $key（從備份還原，不要重產：重產的鑰匙已安裝的程式不認）" }
if (-not (Test-Path -LiteralPath (Join-Path $root 'signing\keystore.properties'))) {
  throw '沒有 signing\keystore.properties：release APK 會退到 debug 金鑰簽，手機上的舊版無法升級安裝'
}
$notesPath = (Resolve-Path -LiteralPath $Notes).Path

# 兩個平台的版本號要跟 -Version 一樣；versionCode 要比發佈過的每一版都大
$cargoToml = Get-Content -LiteralPath (Join-Path $desktop 'Cargo.toml') -Raw -Encoding UTF8
$cargoVersion = [regex]::Match($cargoToml, '(?ms)^\[workspace\.package\][^\[]*?^\s*version\s*=\s*"(?<v>[^"]+)"').Groups['v'].Value
$gradle = Get-Content -LiteralPath (Join-Path $android 'app\build.gradle.kts') -Raw -Encoding UTF8
$versionName = [regex]::Match($gradle, 'versionName\s*=\s*"(?<v>[^"]+)"').Groups['v'].Value
$versionCodeText = [regex]::Match($gradle, 'versionCode\s*=\s*(?<c>\d+)').Groups['c'].Value
if (-not $versionCodeText) { throw '讀不到 android\app\build.gradle.kts 的 versionCode' }
$versionCode = [int]$versionCodeText
$mismatch = @()
if ($cargoVersion -ne $Version) { $mismatch += "desktop\Cargo.toml [workspace.package] version = $cargoVersion" }
if ($versionName -ne $Version) { $mismatch += "android\app\build.gradle.kts versionName = $versionName" }
if ($mismatch) { throw "版本號跟 -Version $Version 不一致，先改成一樣：`n  $($mismatch -join "`n  ")" }

$released = Join-Path $root 'release-notes\released.tsv'
$history = @(if (Test-Path -LiteralPath $released) { Import-Csv -LiteralPath $released -Delimiter "`t" -Encoding UTF8 })
foreach ($h in $history) {
  if ($Rehearse) { break }
  if ([version]$h.version -ge [version]$Version) { throw "v$($h.version) 已經發佈過（$($h.date)），新版本號要比它大" }
  if ([int]$h.versionCode -ge $versionCode) { throw "versionCode $versionCode 不比已發佈的 v$($h.version)（versionCode $($h.versionCode)）大：Android 不讓它覆蓋安裝" }
}

$verDir = Join-Path $dist $(if ($Rehearse) { "$Version-rehearse" } else { $Version })
$setup = Join-Path $verDir "Windows\Ladder0050-Setup-$Version.exe"
$apk = Join-Path $verDir "Android\ladder-0050-$Version.apk"
$wearApk = Join-Path $verDir "Wear\ladder-0050-wear-$Version.apk"
$signDir = Join-Path $verDir '更新簽章'
foreach ($d in (Split-Path -Parent $setup), (Split-Path -Parent $apk), (Split-Path -Parent $wearApk), $signDir) { New-Item -ItemType Directory -Force -Path $d | Out-Null }

if (-not $SkipBuild) {
  if (-not $env:JAVA_HOME) { $env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr' }
  if (-not $env:ANDROID_HOME) { $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk" }
  Push-Location $android
  try {
    Invoke-Native { .\gradlew.bat :app:assembleRelease :wear:assembleRelease }
    $code = $LASTEXITCODE
    Invoke-Native { .\gradlew.bat --stop } | Out-Null
    if ($code) { throw "gradlew assembleRelease 失敗（exit $code）" }
  } finally { Pop-Location }
  # 中文路徑下 build 目錄在 %USERPROFILE%\.ladder-build\<模組>（android\build.gradle.kts）；手錶與手機同一組版本號
  foreach ($pair in @(@('app', $apk), @('wear', $wearApk))) {
    $module, $dest = $pair
    $apkDir = if ($android -match '[^\x00-\x7f]') { Join-Path $env:USERPROFILE ".ladder-build\$module\outputs\apk\release" } else { Join-Path $android "$module\build\outputs\apk\release" }
    $meta = (Get-Content -LiteralPath (Join-Path $apkDir 'output-metadata.json') -Raw -Encoding UTF8 | ConvertFrom-Json).elements[0]
    if ($meta.versionName -ne $Version -or [int]$meta.versionCode -ne $versionCode) {
      throw "編出來的 $module APK 是 $($meta.versionName)（versionCode $($meta.versionCode)），不是 $Version（$versionCode）"
    }
    Copy-Item -LiteralPath (Join-Path $apkDir $meta.outputFile) -Destination $dest -Force
  }

  Invoke-Native { & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot 'build-installer.ps1') -Release -InstallerDir (Split-Path -Parent $setup) }
  if ($LASTEXITCODE) { throw "build-installer 失敗（exit $LASTEXITCODE）" }
}
foreach ($f in $setup, $apk, $wearApk) { if (-not (Test-Path -LiteralPath $f)) { throw "沒有 $f" } }

Push-Location $desktop
try {
  Invoke-Native { cargo build --offline --release -p ladder-admin }
  if ($LASTEXITCODE) { throw 'ladder-admin 編譯失敗' }
} finally { Pop-Location }
$admin = Join-Path $desktop 'target\release\ladder-admin.exe'

$manifest = Join-Path $signDir 'update.json'
$sig = Join-Path $signDir 'update.sig'
Invoke-Native { & $admin manifest --version $Version --windows $setup --android $apk --notes $notesPath --out $manifest }
if ($LASTEXITCODE) { throw '產生 update.json 失敗' }
Invoke-Native { & $admin sign $manifest --key $key --out $sig }
if ($LASTEXITCODE) { throw '簽章失敗' }
Invoke-Native { & $admin verify $manifest $sig }
if ($LASTEXITCODE) { throw '用程式內建公鑰驗不過：update.rs 的 PUBLIC_KEY 跟 keys\update-signing.key 不是同一對' }

# update.json 裡的大小與 SHA-256 是 ladder-admin 算的；這裡用 Get-FileHash 再算一次對照
$m = Get-Content -LiteralPath $manifest -Raw -Encoding UTF8 | ConvertFrom-Json
foreach ($pair in @(@($setup, $m.windows), @($apk, $m.android))) {
  $file, $info = $pair
  $hash = (Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash.ToLower()
  $size = (Get-Item -LiteralPath $file).Length
  if ($hash -ne $info.sha256 -or $size -ne [long]$info.size) { throw "$(Split-Path -Leaf $file) 的大小或 SHA-256 跟 update.json 對不起來" }
}

$notesJson = Get-Content -LiteralPath $notesPath -Raw -Encoding UTF8 | ConvertFrom-Json
$wearHash = (Get-FileHash -LiteralPath $wearApk -Algorithm SHA256).Hash.ToLower()
$wearSize = (Get-Item -LiteralPath $wearApk).Length
# check_dist.py 用這張表核對手錶 APK 的大小與 SHA-256（它不在 update.json 裡）
$body = @("## 0050 加減碼 $Version", '', $notesJson.'zh-TW', '', '| 檔案 | 大小（bytes） | SHA-256 |', '|---|---|---|',
  "| $(Split-Path -Leaf $setup) | $($m.windows.size) | $($m.windows.sha256) |",
  "| $(Split-Path -Leaf $apk) | $($m.android.size) | $($m.android.sha256) |",
  "| $(Split-Path -Leaf $wearApk) | $wearSize | $wearHash |") -join "`n"
$bodyFile = Join-Path $signDir 'release-body.md'
[IO.File]::WriteAllText($bodyFile, $body, (New-Object Text.UTF8Encoding $false))

# 只留最新 3 版：dist\ 底下名字是 x.y.z 的資料夾照版本排序，其餘的舊資料夾與根目錄散放的檔一律清掉
$keep = 3
if (-not $Rehearse) {
  $verDirs = @(Get-ChildItem -LiteralPath $dist -Directory | Where-Object { $_.Name -match '^\d+\.\d+\.\d+$' } | Sort-Object { [version]$_.Name } -Descending)
  foreach ($old in ($verDirs | Select-Object -Skip $keep)) {
    Remove-Item -LiteralPath $old.FullName -Recurse -Force
    Write-Host "清掉舊版：dist\$($old.Name)"
  }
  foreach ($loose in (Get-ChildItem -LiteralPath $dist -File)) {
    Remove-Item -LiteralPath $loose.FullName -Force
    Write-Host "清掉 dist\ 根目錄的舊檔：$($loose.Name)"
  }
}

Write-Host "$(if ($Rehearse) { '（彩排）' })要上傳到 $repo 的 v$Version（$(Split-Path -Leaf $verDir)）："
foreach ($f in $setup, $apk, $wearApk, $manifest, $sig) {
  Write-Host ("  {0}  {1:N0} bytes  sha256 {2}" -f (Split-Path -Leaf $f), (Get-Item -LiteralPath $f).Length, (Get-FileHash -LiteralPath $f -Algorithm SHA256).Hash.ToLower())
}
if (-not $Publish) { Write-Host '（沒加 -Publish，沒有上傳）'; exit 0 }

if (-not (Get-Command gh -ErrorAction SilentlyContinue)) { throw '找不到 gh（GitHub CLI）' }
Invoke-Native { gh release create "v$Version" $setup $apk $wearApk $manifest $sig --repo $repo --title "0050 加減碼 $Version" --notes-file $bodyFile }
if ($LASTEXITCODE) { throw "gh release create 失敗（exit $LASTEXITCODE）" }
if (-not (Test-Path -LiteralPath $released)) {
  [IO.File]::WriteAllText($released, "version`tversionCode`tdate`n", (New-Object Text.UTF8Encoding $false))
}
[IO.File]::AppendAllText($released, "$Version`t$versionCode`t$(Get-Date -Format yyyy-MM-dd)`n", (New-Object Text.UTF8Encoding $false))
gh release view "v$Version" --repo $repo --json tagName,assets --jq '.tagName, .assets[].name'  # jq 字串不能含雙引號：PS 5.1 傳給外部指令時會拆成兩個參數

# GitHub 也只留最新 3 版（使用者 2026-11-30：「現在開始保留3個版本」）。程式查更新只看最新那版，刪舊的不影響已安裝的程式。
$tags = @(Invoke-Native { gh release list --repo $repo --limit 100 --json tagName --jq '.[].tagName' } | Where-Object { $_ -match '^v\d+\.\d+\.\d+$' } | Sort-Object { [version]$_.Substring(1) } -Descending)
if ($LASTEXITCODE) { Write-Warning "列不出 GitHub 上的 release，這次沒清舊版（exit $LASTEXITCODE）"; exit 0 }
foreach ($old in ($tags | Select-Object -Skip $keep)) {
  Invoke-Native { gh release delete $old --repo $repo --yes --cleanup-tag }
  if ($LASTEXITCODE) { Write-Warning "刪不掉 GitHub 上的 $old（exit $LASTEXITCODE）" } else { Write-Host "GitHub 清掉舊版：$old" }
}
