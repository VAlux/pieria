# Installs the checksummed Pieria CLI for Windows.
param(
	[string]$Version = $(if ($env:PIERIA_VERSION) { $env:PIERIA_VERSION } else { "latest" }),
	[string]$Repo = $(if ($env:PIERIA_REPO) { $env:PIERIA_REPO } else { "VAlux/pieria" }),
	[string]$InstallDir = $(if ($env:PIERIA_HOME) { $env:PIERIA_HOME } else { "$env:LOCALAPPDATA\Pieria" }),
	[string]$BaseUrl = $env:PIERIA_BASE_URL,   # override download host (mirror / local testing)
	[switch]$NoService,
	[switch]$NoPath,
	# "0"/"false" read as $true in a plain boolean cast, so match install.sh and
	# treat only affirmative values as opting in.
	[switch]$AllowUnsupported = $(if ($env:PIERIA_ALLOW_UNSUPPORTED -and
		$env:PIERIA_ALLOW_UNSUPPORTED -notin @("0", "n", "no", "false")) { $true } else { $false }),
	[switch]$DryRun
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

function Write-Step([string]$Message) { Write-Host "==> $Message" }
function Write-Warn([string]$Message) { Write-Warning $Message }

# Windows platforms the release workflow actually builds
# (.github/workflows/release.yml). Anything else has no asset to download, so the
# install is stopped up front rather than left to surface as a 404.
$SupportedPlatforms = @("windows-x86_64")

# --- platform detection ------------------------------------------------------
# Maps the process architecture to the os-arch slug used by release assets and
# packaging\native\. Windows ships x86_64; warn (but try) on anything else.
function Get-Platform {
	$arch = $env:PROCESSOR_ARCHITECTURE
	switch ($arch) {
		"AMD64" { return "windows-x86_64" }
		"ARM64" { return "windows-aarch64" }
		default {
			Write-Warn "Unrecognized architecture '$arch'; attempting 'windows-x86_64'."
			return "windows-x86_64"
		}
	}
}

# Preflight: stop before any download when the detected platform has no release
# build. -AllowUnsupported keeps the best-effort behaviour for anyone serving a
# self-built archive through -BaseUrl.
function Assert-SupportedPlatform([string]$Platform) {
	if ($SupportedPlatforms -contains $Platform) { return }
	if ($AllowUnsupported) {
		Write-Warn "no release build is published for '$Platform'; continuing because -AllowUnsupported was given."
		return
	}
	throw @"
no release build for '$Platform'.
Published Windows platform: $($SupportedPlatforms -join ', ').
Build from source with '.\gradlew.bat :cli:cliDist', or re-run with
-AllowUnsupported (use -BaseUrl to serve your own archive).
"@
}

# Resolve the release base URL. A pinned tag uses .../download/<tag>/; "latest"
# uses GitHub's .../latest/download/ redirect. -BaseUrl overrides both.
function Get-ReleaseBase {
	if ($BaseUrl) { return $BaseUrl.TrimEnd("/") }
	if ($Version -eq "latest") { return "https://github.com/$Repo/releases/latest/download" }
	return "https://github.com/$Repo/releases/download/$Version"
}

function Invoke-Download([string]$Url, [string]$Dest) {
	if ($DryRun) { Write-Host "download $Url -> $Dest"; return }
	Invoke-WebRequest -Uri $Url -OutFile $Dest -UseBasicParsing
}

$platform = Get-Platform
Assert-SupportedPlatform $platform
$releaseBase = Get-ReleaseBase
$binDir = Join-Path $InstallDir "bin"
$cliExe = Join-Path $binDir "pieria.exe"
$zipName = "pieria-cli-$platform.zip"

if ($DryRun) {
	Write-Step "Download $releaseBase/$zipName and $releaseBase/checksums.txt."
	Write-Step "Verify checksum and install $cliExe."
	return
}

$work = Join-Path ([System.IO.Path]::GetTempPath()) ("pieria-install-" + [System.IO.Path]::GetRandomFileName())
New-Item -ItemType Directory -Path $work | Out-Null
$staged = $null
try {
	$zipPath = Join-Path $work $zipName
	$checksumsPath = Join-Path $work "checksums.txt"
	Invoke-Download "$releaseBase/$zipName" $zipPath
	Invoke-Download "$releaseBase/checksums.txt" $checksumsPath

	$pattern = '^([0-9A-Fa-f]{64})\s+\*?' + [regex]::Escape($zipName) + '\s*$'
	$line = Select-String -Path $checksumsPath -Pattern $pattern | Select-Object -First 1
	if (-not $line) { throw "no checksum entry for $zipName." }
	$expected = $line.Matches[0].Groups[1].Value
	$actual = (Get-FileHash -Path $zipPath -Algorithm SHA256).Hash
	if ($actual -ne $expected) { throw "checksum mismatch for $zipName." }
	Write-Step "checksum verified"

	Expand-Archive -LiteralPath $zipPath -DestinationPath $work
	$source = Join-Path $work "bin\pieria.exe"
	$stamp = Join-Path $work "bin\version.txt"
	if (-not (Test-Path -LiteralPath $source -PathType Leaf) -or
	    -not (Test-Path -LiteralPath $stamp -PathType Leaf)) { throw "malformed CLI archive." }

	New-Item -ItemType Directory -Force -Path $binDir | Out-Null
	$staged = Join-Path $binDir (".pieria-" + [System.IO.Path]::GetRandomFileName())
	Copy-Item -LiteralPath $source -Destination $staged
	if ([System.IO.File]::Exists($cliExe)) {
		[System.IO.File]::Replace($staged, $cliExe, $null)
	} else {
		[System.IO.File]::Move($staged, $cliExe)
	}
	Copy-Item -LiteralPath $stamp -Destination (Join-Path $binDir "version.txt") -Force
} finally {
	if ($staged -and (Test-Path -LiteralPath $staged)) { Remove-Item -LiteralPath $staged -Force }
	Remove-Item -LiteralPath $work -Recurse -Force
}

if (-not $NoPath) {
	$userPath = [Environment]::GetEnvironmentVariable("Path", "User")
	$entries = @($userPath -split ';' | Where-Object { $_ })
	if ($entries -notcontains $binDir) {
		[Environment]::SetEnvironmentVariable("Path", (($entries + $binDir) -join ';'), "User")
		$env:Path = "$env:Path;$binDir"
	}
}

Write-Step "Pieria CLI installed at $cliExe."
Write-Step "Start Pieria from the directory containing compose.yaml with 'docker compose up -d'."
