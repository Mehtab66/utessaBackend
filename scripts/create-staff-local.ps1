# Makes a Utessa staff (platform SUPERADMIN) account on this computer. Asks for the password, never shows or saves it.
# Unlike create-superadmin.sh it refuses an email that a practice user already has, so nobody loses their practice.
param(
    [string]$Email = 'staff@utessa.local',
    [string]$FullName = 'Utessa Staff',
    [string]$Database = 'utessa_crm',
    [string]$Psql = 'C:\Program Files\PostgreSQL\17\bin\psql.exe'
)
$ErrorActionPreference = 'Stop'

$settings = @{}
foreach ($line in Get-Content (Join-Path $PSScriptRoot '..\.env')) {
    if ($line -match '^(DB_USERNAME|DB_PASSWORD)=(.*)$') { $settings[$Matches[1]] = $Matches[2].Trim().Trim('"').Trim("'") }
}

function Read-Password([string]$Prompt) {
    $secure = Read-Host $Prompt -AsSecureString
    return (New-Object System.Net.NetworkCredential('', $secure)).Password
}

$password = $env:UTESSA_STAFF_PASSWORD
if (-not $password) {
    $password = Read-Password 'Choose a password (12 characters or more)'
    if ($password -cne (Read-Password 'Type it again')) { Write-Host 'The passwords are different. Nothing was changed.'; exit 1 }
}
$bytes = [System.Text.Encoding]::UTF8.GetByteCount($password)
if ($password.Length -lt 12 -or $bytes -gt 72) { Write-Host 'Use 12 to 72 characters. Nothing was changed.'; exit 1 }

$sql = @'
\getenv email STAFF_EMAIL
\getenv name STAFF_NAME
\getenv pw STAFF_PW
SET client_min_messages = warning;
SET log_min_error_statement = panic;
CREATE EXTENSION IF NOT EXISTS pgcrypto;
INSERT INTO users (id, email, password_hash, full_name, email_verified, platform_role, created_at, updated_at)
VALUES (gen_random_uuid(), lower(:'email'), crypt(:'pw', gen_salt('bf', 10)), :'name', TRUE, 'SUPERADMIN', NOW(), NOW())
ON CONFLICT (email) DO UPDATE SET password_hash = EXCLUDED.password_hash, updated_at = NOW()
WHERE users.platform_role = 'SUPERADMIN'
RETURNING 'SAVED';
'@

try {
    $env:PGPASSWORD = $settings['DB_PASSWORD']
    $env:PGCLIENTENCODING = 'UTF8'
    $env:STAFF_EMAIL = $Email
    $env:STAFF_NAME = $FullName
    $env:STAFF_PW = $password
    $out = $sql | & $Psql -h localhost -U $settings['DB_USERNAME'] -d $Database -X -q -t -A -v ON_ERROR_STOP=1
    if ($LASTEXITCODE -ne 0) { Write-Host 'The account was not made. See the message above.'; exit 1 }
    if ("$out" -notmatch 'SAVED') { Write-Host "$Email already belongs to a practice user. Choose another email. Nothing was changed."; exit 1 }
    Write-Host "Done. Sign in at http://localhost:5173/login with $Email"
} finally {
    Remove-Item Env:PGPASSWORD, Env:STAFF_PW, Env:STAFF_EMAIL, Env:STAFF_NAME, Env:PGCLIENTENCODING -ErrorAction SilentlyContinue
}
