# Builds SteamBridge.exe with the C# compiler that comes with Windows; nothing to install.
$csc = "$env:WINDIR\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
& $csc /nologo /optimize+ /platform:x64 "/out:$PSScriptRoot\SteamBridge.exe" "$PSScriptRoot\SteamBridge.cs"
exit $LASTEXITCODE
