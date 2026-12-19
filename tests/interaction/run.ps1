param([Parameter(Mandatory)][string]$KotlinLib,[Parameter(Mandatory)][string]$AndroidJson)
$ErrorActionPreference='Stop'
$project=(Resolve-Path "$PSScriptRoot/../..").Path
$src="$project/app/src/main/java/com/incremental/reading"
$temp=New-Item -ItemType Directory -Path (Join-Path ([IO.Path]::GetTempPath()) ("kn-flow-"+[guid]::NewGuid().ToString("N")))
$before=@{}
foreach($key in 'ANDROID_PROJECT','KN_DIALOG_FLOW','LOOP_CP'){$before[$key]=[Environment]::GetEnvironmentVariable($key)}
try {
    # 只截取 MainActivity 的嵌套桥接类，在临时编译单元中放开测试可见性。
    $source=Get-Content "$src/MainActivity.kt" -Raw -Encoding utf8
    $start=$source.IndexOf('    private class NativeBridge(')
    if($start -lt 0){throw 'NativeBridge not found'}
    $body=$source.Substring($start,$source.LastIndexOf('}')-$start).Replace('private class NativeBridge','internal class NativeBridge')
    "package com.incremental.reading`nimport android.webkit.JavascriptInterface`nimport org.json.JSONObject`nimport org.json.JSONArray`n$body"|Set-Content "$temp/Bridge.kt" -Encoding utf8
    $files=Get-ChildItem "$src/*.kt","$project/tests/*.kt","$project/tests/jvm/*.kt","$PSScriptRoot/*.kt" | Where-Object {$_.Name -notin 'MainActivity.kt','CardImages.kt','CardMedia.kt'}
    $env:LOOP_CP="$temp/flow.jar;$AndroidJson;$KotlinLib/kotlin-stdlib-2.4.10.jar"
    java '-Dfile.encoding=UTF-8' -cp "$KotlinLib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath "$AndroidJson;$KotlinLib/kotlin-stdlib-2.4.10.jar" @($files.FullName) "$temp/Bridge.kt" -d "$temp/flow.jar"
    if($LASTEXITCODE){throw 'Kotlin compilation failed'}
    $env:ANDROID_PROJECT=$project
    $env:KN_DIALOG_FLOW='1'
    node --test --test-name-pattern='^共享邀请、编辑草稿、换库确认与返回页面联测$' "$project/tests/restore-install.cjs"
    if($LASTEXITCODE){throw 'Dialog flow failed'}
} finally {
    foreach($key in $before.Keys){[Environment]::SetEnvironmentVariable($key,$before[$key])}
    foreach($file in 'Bridge.kt','flow.jar'){
        $path=Join-Path $temp $file
        if(Test-Path -LiteralPath $path){Remove-Item -LiteralPath $path}
    }
    [IO.Directory]::Delete($temp.FullName)
}
