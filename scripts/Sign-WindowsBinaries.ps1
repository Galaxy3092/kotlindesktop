param(
    [Parameter(Mandatory = $true)]
    [string[]]$Paths,
    [string]$PfxBase64 = $env:SIGN_CERT_PFX,
    [string]$PfxPath = $env:SIGN_CERT_PATH,
    [string]$Password = $env:SIGN_CERT_PASSWORD,
    [switch]$RequireSigning,
    [switch]$ForceResign
)

$ErrorActionPreference = 'Stop'

$resolvedPfx = $null
$tempPfx = $null

try {
    if (-not [string]::IsNullOrWhiteSpace($PfxPath) -and (Test-Path $PfxPath)) {
        $resolvedPfx = (Resolve-Path $PfxPath).Path
    } elseif (-not [string]::IsNullOrWhiteSpace($PfxBase64)) {
        $tempPfx = Join-Path ([IO.Path]::GetTempPath()) ("anilife-signing-" + [Guid]::NewGuid().ToString("N") + ".pfx")
        [IO.File]::WriteAllBytes($tempPfx, [Convert]::FromBase64String($PfxBase64))
        $resolvedPfx = $tempPfx
    }

    if (-not $resolvedPfx) {
        if ($RequireSigning) {
            throw "Windows code signing certificate is not configured (set SIGN_CERT_PFX or SIGN_CERT_PATH)."
        }
        Write-Host "Skipping Windows binary signing: SIGN_CERT_PFX / SIGN_CERT_PATH is not set."
        exit 0
    }

    $signtool = "${env:ProgramFiles(x86)}\Windows Kits\10\bin\10.0.26100.0\x64\signtool.exe"
    if (-not (Test-Path $signtool)) {
        $found = Get-ChildItem "${env:ProgramFiles(x86)}\Windows Kits\10\bin" -Recurse -Filter signtool.exe -ErrorAction SilentlyContinue |
            Where-Object { $_.FullName -match '\\x64\\signtool\.exe$' } |
            Sort-Object FullName -Descending |
            Select-Object -First 1
        if (-not $found) {
            $found = Get-Command signtool.exe -ErrorAction SilentlyContinue
            $signtool = if ($found) { $found.Source } else { $null }
        } else {
            $signtool = $found.FullName
        }
    }
    if (-not $signtool -or -not (Test-Path $signtool)) {
        throw "SignTool (signtool.exe) was not found."
    }

    $targets = New-Object 'System.Collections.Generic.List[string]'
    $seen = New-Object 'System.Collections.Generic.HashSet[string]' ([StringComparer]::OrdinalIgnoreCase)

    foreach ($entry in $Paths) {
        if (-not (Test-Path $entry)) {
            continue
        }
        $item = Get-Item $entry
        if ($item.PSIsContainer) {
            Get-ChildItem -Path $item.FullName -Recurse -File -Include *.exe, *.dll, *.msi | ForEach-Object {
                if ($seen.Add($_.FullName)) {
                    $targets.Add($_.FullName)
                }
            }
        } elseif ($seen.Add($item.FullName)) {
            $targets.Add($item.FullName)
        }
    }

    if ($targets.Count -eq 0) {
        Write-Host "No Windows binaries found to sign."
        exit 0
    }

    foreach ($file in $targets) {
        if (-not $ForceResign) {
            $sig = Get-AuthenticodeSignature -FilePath $file
            if ($sig.Status -eq 'Valid') {
                Write-Host "Keeping existing valid signature: $file"
                continue
            }
        }

        $signed = $false
        for ($attempt = 1; $attempt -le 2; $attempt++) {
            $signArgs = @('sign', '/f', $resolvedPfx)
            if (-not [string]::IsNullOrEmpty($Password)) {
                $signArgs += @('/p', $Password)
            }
            $signArgs += @('/fd', 'SHA256', '/tr', 'http://timestamp.digicert.com', '/td', 'SHA256', $file)

            & $signtool @signArgs
            if ($LASTEXITCODE -eq 0) {
                $signed = $true
                break
            }
            if ($attempt -lt 2) {
                Start-Sleep -Seconds 2
            }
        }
        if (-not $signed) {
            throw "Signing failed for $file"
        }
    }
} finally {
    if ($tempPfx -and (Test-Path $tempPfx)) {
        Remove-Item $tempPfx -Force -ErrorAction SilentlyContinue
    }
}
