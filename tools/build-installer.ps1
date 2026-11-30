# 編 Windows 安裝程式：cargo build --release → 產 firebase.json → ISCC → dist\<版本>\Windows\Ladder0050-Setup-<版本>.exe
# 只編譯，不執行安裝檔；要裝由使用者自己雙擊。
# 用法：powershell -ExecutionPolicy Bypass -File tools\build-installer.ps1 [-Release] [-SkipCargo] [-DryRun] [-InstallerDir <資料夾>]
#   -DryRun：只產 desktop\target\installer-stage\firebase.json 並印出它的鍵名，不編 exe、不跑 ISCC。
#   -InstallerDir：安裝檔放哪（預設 dist\<版本>\Windows）；publish-release.ps1 -Rehearse 用它避開已發佈那版的原檔。
#   -Release：公開發佈用。exe 裡的本機路徑（使用者資料夾、專案資料夾、cargo registry）換成中性的字，編到 target\x86_64-pc-windows-msvc\release，
#     再檢查 exe 裡沒有本機路徑。明寫 --target 是為了讓 rustflags 不套到 build script：沿用已經編好的 build script，不重新連結（這台的防毒攔過新編的 build script）。
[CmdletBinding()]
param(
  [switch]$Release,
  [switch]$SkipCargo,
  [switch]$DryRun,
  [string]$InstallerDir
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$desktop = Join-Path $root 'desktop'
$triple = 'x86_64-pc-windows-msvc'
$outDir = if ($Release) { Join-Path $desktop "target\$triple\release" } else { Join-Path $desktop 'target\release' }

# exe 旁的 firebase.json（sync.rs 的 BundledFirebase）：google-services.json 的 projectId、apiKey，加上 oauth.json 的桌面 OAuth 用戶端。
# 兩個原檔都不打包；值不印出來，只印鍵名。沒有 google-services.json 回 $null。
function New-FirebaseJson {
  $google = Join-Path $root 'google-services.json'
  if (-not (Test-Path -LiteralPath $google)) {
    Write-Warning '專案根沒有 google-services.json：安裝檔不帶 firebase.json，使用者要在設定頁自己填 Firebase 專案 ID 與 API 金鑰，也不能用 Google 登入'
    return $null
  }
  $g = Get-Content -LiteralPath $google -Raw -Encoding UTF8 | ConvertFrom-Json
  $projectId = [string]$g.project_info.project_id
  $apiKey = @($g.client | ForEach-Object { $_.api_key } | ForEach-Object { [string]$_.current_key } | Where-Object { $_ }) | Select-Object -First 1
  if (-not $projectId -or -not $apiKey) { throw 'google-services.json 裡找不到 project_info.project_id 或 client[].api_key[].current_key' }
  $fields = [ordered]@{ projectId = $projectId; apiKey = $apiKey }
  $oauth = Join-Path $root 'oauth.json'
  if (Test-Path -LiteralPath $oauth) {
    $o = Get-Content -LiteralPath $oauth -Raw -Encoding UTF8 | ConvertFrom-Json
    if (-not $o.desktopClientId -or -not $o.desktopClientSecret) { throw 'oauth.json 裡沒有 desktopClientId 或 desktopClientSecret' }
    $fields.desktopClientId = [string]$o.desktopClientId
    $fields.desktopClientSecret = [string]$o.desktopClientSecret
  } elseif ($Release) {
    throw '專案根沒有 oauth.json：公開發佈的版本不能沒有 Google 登入'
  } else {
    Write-Warning '專案根沒有 oauth.json：這版的設定頁會顯示「這版沒有設定 Google 登入」'
  }
  $stage = Join-Path $desktop 'target\installer-stage'
  New-Item -ItemType Directory -Force -Path $stage | Out-Null
  $path = Join-Path $stage 'firebase.json'
  [IO.File]::WriteAllText($path, ($fields | ConvertTo-Json -Compress), (New-Object Text.UTF8Encoding $false))  # 不帶 BOM：serde_json 讀不了 BOM
  Write-Host "firebase.json：$path（鍵：$($fields.Keys -join '、')）"
  return $path
}

if ($DryRun) {
  New-FirebaseJson | Out-Null
  return
}

$iscc = @("$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe", "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe", "$env:ProgramFiles\Inno Setup 6\ISCC.exe") |
  Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
if (-not $iscc) {
  throw @'
找不到 Inno Setup 6 的 ISCC.exe。請自己安裝後再跑一次（這支腳本不會自動下載或安裝）：
  官方下載頁 https://jrsoftware.org/isdl.php ，或 winget install JRSoftware.InnoSetup
  找的位置：%LOCALAPPDATA%\Programs\Inno Setup 6\、Program Files (x86)\Inno Setup 6\、Program Files\Inno Setup 6\
'@
}

# 專案 target 裡的 exe 還開著，cargo 寫不進去
$ours = @(Get-Process ladder-gui, ladder -ErrorAction SilentlyContinue |
  Where-Object { $_.Path -and $_.Path.StartsWith((Join-Path $desktop 'target'), [StringComparison]::OrdinalIgnoreCase) })
if ($ours) { throw "專案裡的 ladder-gui.exe 或 ladder.exe 還在跑（PID $($ours.Id -join ', ')），先結束它們" }

if (-not $SkipCargo) {
  Push-Location $desktop
  $ErrorActionPreference = 'Continue'  # cargo 的進度印在 stderr；被轉向時 PS 5.1 會當成錯誤，成敗只看結束碼
  try {
    if ($Release) {
      $registry = Join-Path $env:USERPROFILE '.cargo\registry\src'
      $sep = [char]0x1f
      # rustc 用最後一條符合的規則：越具體越後面
      $env:CARGO_ENCODED_RUSTFLAGS = @("--remap-path-prefix=$env:USERPROFILE=home", "--remap-path-prefix=$registry=crates", "--remap-path-prefix=$desktop=ladder") -join $sep
      try {
        cargo build --offline --release --target $triple -p ladder-gui -p ladder-cli
      } finally { Remove-Item Env:CARGO_ENCODED_RUSTFLAGS }
    } else {
      cargo build --offline --release -p ladder-gui -p ladder-cli
    }
    if ($LASTEXITCODE) { throw "cargo build 失敗（exit $LASTEXITCODE）" }
  } finally { Pop-Location; $ErrorActionPreference = 'Stop' }
}
foreach ($exe in 'ladder-gui.exe', 'ladder.exe') {
  $p = Join-Path $outDir $exe
  if (-not (Test-Path -LiteralPath $p)) { throw "沒有 $p" }
  if ($Release) {
    $text = [Text.Encoding]::UTF8.GetString([IO.File]::ReadAllBytes($p))
    foreach ($leak in @($env:USERPROFILE, $desktop, (Split-Path $root -Parent))) {
      if ($text.Contains($leak)) { throw "$exe 裡還有本機路徑「$leak」，不能公開發佈" }
    }
  }
}

$cargoToml = Get-Content -LiteralPath (Join-Path $desktop 'Cargo.toml') -Raw -Encoding UTF8
$version = [regex]::Match($cargoToml, '(?ms)^\[workspace\.package\][^\[]*?^\s*version\s*=\s*"(?<v>[^"]+)"').Groups['v'].Value
if (-not $version) { throw '讀不到 desktop\Cargo.toml [workspace.package] 的 version' }

$isccDefines = @("/DAppVersion=$version", "/DReleaseDir=$outDir")
$firebase = New-FirebaseJson
if ($firebase) { $isccDefines += "/DFirebaseJson=$firebase" }

$dist = if ($InstallerDir) { $InstallerDir } else { Join-Path $root "dist\$version\Windows" }
New-Item -ItemType Directory -Force -Path $dist | Out-Null
$ErrorActionPreference = 'Continue'
& $iscc /Q @isccDefines "/DOutputDir=$dist" (Join-Path $root 'installer\ladder.iss')
$code = $LASTEXITCODE
$ErrorActionPreference = 'Stop'
if ($code) { throw "安裝程式編譯失敗（ISCC exit $code）" }

$setup = Join-Path $dist "Ladder0050-Setup-$version.exe"
if (-not (Test-Path -LiteralPath $setup)) { throw "ISCC 跑完卻沒有 $setup" }
Write-Host "安裝檔：$setup"
Write-Host ("大小：{0:N0} bytes" -f (Get-Item -LiteralPath $setup).Length)
Write-Host "SHA-256：$((Get-FileHash -LiteralPath $setup -Algorithm SHA256).Hash.ToLower())"
