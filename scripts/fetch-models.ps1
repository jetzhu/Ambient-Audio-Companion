# Fetch Whisper.cpp 模型到 assets/models/。
# clone repo 后首次构建前跑一次:
#     pwsh scripts/fetch-models.ps1
#
# .gitignore 排除了 assets/models/,所以每个 dev 都要自己跑(只一次)。
# 朋友拿到打包好的 APK 不需要,APK 已经把模型嵌进去了。

$ErrorActionPreference = 'Stop'

$models = @(
    @{
        Name = 'ggml-base-q5_1.bin'
        Url  = 'https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q5_1.bin'
        # 实测 ~57 MB,默认生产模型
    },
    @{
        Name = 'ggml-tiny-q5_1.bin'
        Url  = 'https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny-q5_1.bin'
        # ~31 MB,实时转写候选(中文质量待验证)
    }
)

$destDir = Join-Path $PSScriptRoot '..' 'app' 'src' 'main' 'assets' 'models'
$destDir = [System.IO.Path]::GetFullPath($destDir)
if (-not (Test-Path $destDir)) {
    New-Item -ItemType Directory -Force -Path $destDir | Out-Null
}

foreach ($m in $models) {
    $dest = Join-Path $destDir $m.Name
    if (Test-Path $dest) {
        $sizeMb = [math]::Round((Get-Item $dest).Length / 1MB, 1)
        Write-Host "[skip] $($m.Name) 已存在 ($sizeMb MB)"
        continue
    }
    Write-Host "[fetch] $($m.Name) <- $($m.Url)"
    Invoke-WebRequest -Uri $m.Url -OutFile $dest
    $sizeMb = [math]::Round((Get-Item $dest).Length / 1MB, 1)
    Write-Host "[done]  $($m.Name) ($sizeMb MB)"
}

Write-Host "`n所有模型就位。可以跑 .\gradlew.bat assembleDebug 了。"
