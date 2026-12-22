#Requires -Version 5.1
[CmdletBinding()]
param([Parameter(Mandatory)][string]$OfflineDirectory)
$ErrorActionPreference='Stop'
Add-Type -AssemblyName System.Security
$folder=(Get-Item -LiteralPath $OfflineDirectory).FullName
if (!$folder.EndsWith('\')) { $folder+='\' }
if ($folder.StartsWith((Split-Path $PSScriptRoot -Parent),[StringComparison]::OrdinalIgnoreCase)) { throw 'Use an offline destination outside the repository.' }
$source=Join-Path $env:LOCALAPPDATA 'FFPMobile\Signing'
$pass=Read-Host 'Enter a new high-entropy backup password from the organization vault' -AsSecureString
$confirm=Read-Host 'Confirm backup password' -AsSecureString
if ($pass.Length -lt 24) { throw 'Use at least 24 characters.' }
$flags=[Security.Cryptography.X509Certificates.X509KeyStorageFlags]'EphemeralKeySet,Exportable'
foreach ($app in 'warehouse','fieldofficers','security') {
    $pkg="org.ffp.mobile.$app"
    $output=Join-Path $folder "$pkg.p12"
    $raw=[Security.Cryptography.ProtectedData]::Unprotect([IO.File]::ReadAllBytes("$source\$pkg.dpapi"),[Text.Encoding]::UTF8.GetBytes($pkg),'CurrentUser')
    try {
        $cert=[Security.Cryptography.X509Certificates.X509Certificate2]::new("$source\$pkg.p12",[Convert]::ToBase64String($raw),$flags)
        try {
            $data=$cert.Export([Security.Cryptography.X509Certificates.X509ContentType]::Pfx,$pass)
            $check=[Security.Cryptography.X509Certificates.X509Certificate2]::new($data,$confirm,$flags)
            try {
                if (!$check.HasPrivateKey -or $check.Thumbprint -ne $cert.Thumbprint) { throw 'Backup failed validation' }
                $file=[IO.File]::Open($output,'CreateNew','Write','None')
                try { $file.Write($data,0,$data.Length) } finally { $file.Dispose() }
                Write-Host "Protected backup created for $pkg"
            } finally { $check.Dispose() }
        } finally { $cert.Dispose() }
    } finally { [Array]::Clear($raw,0,$raw.Length) }
}
