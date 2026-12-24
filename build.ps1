# 一键构建脚本：设置 JAVA_HOME / ANDROID_HOME / 本地 Gradle 缓存后执行构建
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $root

$env:JAVA_HOME = 'C:\needmoveapp\AndroidStudio\jbr'
if (-not (Test-Path $env:JAVA_HOME)) { throw "没找到 JDK: $env:JAVA_HOME" }
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:GRADLE_USER_HOME = Join-Path $root '.gradle-user-home'
if (-not (Test-Path $env:GRADLE_USER_HOME)) {
    $sibling = Join-Path $root '..\..\光影谐振\.gradle-user-home'
    if (Test-Path $sibling) { $env:GRADLE_USER_HOME = (Resolve-Path $sibling).Path }
}

Write-Host "JAVA_HOME=$env:JAVA_HOME"
Write-Host "ANDROID_HOME=$env:ANDROID_HOME"
Write-Host "GRADLE_USER_HOME=$env:GRADLE_USER_HOME"

& "$root\gradlew.bat" :app:assembleDebug --console=plain
if ($LASTEXITCODE -ne 0) { throw "构建失败，退出码 $LASTEXITCODE" }

$apk = Join-Path $root 'app\build\outputs\apk\debug\app-debug.apk'
$ver = ([regex]::Match((Get-Content -Raw -Encoding UTF8 (Join-Path $root 'app\build.gradle')), "versionName\s*=\s*'([^']+)'").Groups[1].Value)
$outName = "局域网文件管理-v$ver-debug.apk"
Copy-Item $apk (Join-Path $root $outName) -Force
Write-Host "`n构建成功: $apk"
Write-Host "已复制到: $(Join-Path $root $outName)"

