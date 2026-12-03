# Collects everything the installer packs into one folder. It only copies files: it starts no program and changes no
# network setting.
#   powershell -File stage.ps1 [-Resources "C:\Program Files\Ember\app\resources"] [-Out stage]
# -Resources is the folder with ember-helper.exe, ember-tunnel.ps1 and tunnel\ (an installed Kotlin Ember has one).
param(
    [string]$Resources = 'C:\Program Files\Ember\app\resources',
    [string]$Out = (Join-Path $PSScriptRoot 'stage'),
    [string]$FirefoxEngine = (Join-Path (Split-Path $PSScriptRoot -Parent | Split-Path -Parent) 'desktop\build\compose\binaries\main\app\Ember'),
    [string]$ArmanCore = (Join-Path (Split-Path $PSScriptRoot -Parent | Split-Path -Parent) 'desktop\build\arman-core\Arman VPN\core')
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$repository = Split-Path $root -Parent
$exe = Join-Path $root 'target\release\ember-ui.exe'
if (-not (Test-Path $exe)) { throw "Build first: cargo build --release -p ember-ui ($exe is missing)" }
if (-not (Test-Path (Join-Path $FirefoxEngine 'Ember.exe'))) { throw "Build the Firefox VPN engine app image first: $FirefoxEngine\Ember.exe is missing" }
foreach ($need in 'arman-vpn-core.exe', 'arman-vpn-tun.exe', 'arman-vpn-tun.exe.sig') {
    if (-not (Test-Path (Join-Path $ArmanCore $need))) { throw "Fetch the verified Arman v1.0.21 core first: $ArmanCore\$need is missing" }
}
foreach ($need in 'ARMAN-GPL-3.0.txt', 'THIRD-PARTY-NOTICES.md') {
    $noticePath = if ($need -eq 'ARMAN-GPL-3.0.txt') { Join-Path $repository "third_party\licenses\$need" } else { Join-Path $repository "third_party\$need" }
    if (-not (Test-Path $noticePath)) { throw "Third-party license file is missing: $noticePath" }
}
foreach ($need in 'ember-helper.exe', 'ember-tunnel.ps1', 'tunnel') {
    if (-not (Test-Path (Join-Path $Resources $need))) { throw "$need is missing from $Resources" }
}
if (Test-Path $Out) { Remove-Item $Out -Recurse -Force }
New-Item -ItemType Directory -Path $Out | Out-Null
# one program in the folder; everything it needs sits in resources\
Copy-Item $exe (Join-Path $Out 'Ember.exe')
$inside = Join-Path $Out 'resources'
New-Item -ItemType Directory -Path $inside | Out-Null
Copy-Item (Join-Path $root 'ember-ui\ui\assets\flags') (Join-Path $inside 'flags') -Recurse
foreach ($need in 'ember-helper.exe', 'ember-tunnel.ps1', 'tunnel') { Copy-Item (Join-Path $Resources $need) $inside -Recurse }
$firefoxInside = Join-Path $inside 'firefox-engine'
New-Item -ItemType Directory -Path $firefoxInside | Out-Null
Copy-Item (Join-Path $FirefoxEngine '*') $firefoxInside -Recurse
# The JVM image includes the desktop app's full resource bundle, but the hidden adapter
# only needs the JVM and app jars. Ember already places VPN assets once under resources\.
$adapterResources = Join-Path $firefoxInside 'app\resources'
if (Test-Path $adapterResources) { Remove-Item $adapterResources -Recurse -Force }
foreach ($need in 'arman-vpn-core.exe', 'arman-vpn-tun.exe', 'arman-vpn-tun.exe.sig') {
    Copy-Item (Join-Path $ArmanCore $need) $firefoxInside
}
$licenses = Join-Path $Out 'licenses'
New-Item -ItemType Directory -Path $licenses | Out-Null
Copy-Item (Join-Path $repository 'third_party\licenses\ARMAN-GPL-3.0.txt') $licenses
Copy-Item (Join-Path $repository 'third_party\THIRD-PARTY-NOTICES.md') $licenses
$relayGuide = Join-Path $Out 'Mozilla API relay'
New-Item -ItemType Directory -Path $relayGuide | Out-Null
Copy-Item (Join-Path $repository 'tools\firefox-relay\worker.js') (Join-Path $relayGuide 'worker.js')
Copy-Item (Join-Path $repository 'tools\firefox-relay\README.md') (Join-Path $relayGuide 'SETUP.md')
$size = (Get-ChildItem $Out -Recurse -File | Measure-Object Length -Sum).Sum / 1MB
'Staged {0:N0} MB in {1}' -f $size, $Out
$iscc = (Get-Command ISCC -ErrorAction SilentlyContinue).Source
if (-not $iscc) { $iscc = @('C:\Program Files (x86)\Inno Setup 6\ISCC.exe', 'C:\Program Files\Inno Setup 6\ISCC.exe') | Where-Object { Test-Path $_ } | Select-Object -First 1 }
if ($iscc) { "Build the installer:  & '$iscc' /DSourceDir='$Out' /DOutputDir='$(Join-Path $PSScriptRoot 'Output')' '$(Join-Path $PSScriptRoot 'ember-rs.iss')'" }
else { 'Inno Setup 6 is not installed; install it (jrsoftware.org), then run ISCC on ember-rs.iss with /DSourceDir pointing at the stage folder.' }
