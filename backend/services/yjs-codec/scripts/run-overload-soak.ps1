param(
    [string]$Maven='D:/apache-maven-3.9.12/bin/mvn.cmd',
    [string]$Repository='D:/apache-maven-3.9.12/mvn_repo',
    [string]$Node='D:/nodejs/node.exe',
    [int]$Seconds=600
)
$ErrorActionPreference='Stop'
if($Seconds -lt 5 -or $Seconds -gt 900){throw 'Seconds must be 5..900'}
$module=[IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../../collaboration-service'))
$groups=@(
    @{routing='affinity';case='hot100-100'},
    @{routing='spread';case='hot100-100'},
    @{routing='affinity';case='hot32-200'}
)
$runs=[Collections.Generic.List[object]]::new()
$oldLoad=$env:COLLAB_LOAD_TEST
Push-Location $module
try {
    $env:COLLAB_LOAD_TEST='true'
    foreach($group in $groups) {
        $before=@(Get-ChildItem target/cluster-load -Directory | ForEach-Object Name)
        $log="target/soak-final-$($group.routing)-$($group.case).log"
        & $Maven -o "-Dmaven.repo.local=$Repository" '-Dtest=DocumentClusterLoadTest' "-Dbenchmark.node=$Node" `
            "-Dload.routing=$($group.routing)" '-Dload.wakeup=true' "-Dload.cases=$($group.case)" `
            "-Dload.seconds=$Seconds" '-Dload.mixed=true' test *> $log
        if($LASTEXITCODE -ne 0){Get-Content $log -Tail 25;throw 'Harness/generator invalid; do not continue comparing capacity'}
        $created=@(Get-ChildItem target/cluster-load -Directory | Where-Object {$_.Name -notin $before})
        if($created.Count -ne 1){throw 'Ambiguous run directory'}
        & $Node ../yjs-codec/scripts/summarize-load.mjs $created[0].FullName | Out-Null
        if($LASTEXITCODE -ne 0){throw 'Summary failed'}
        $runs.Add(@{routing=$group.routing;case=$group.case;scope=$created[0].Name;directory=$created[0].FullName})
        $runs | ConvertTo-Json -Depth 6 | Set-Content -Encoding utf8 target/overload-final-runs.json
        Write-Output "SOAK_COMPLETE routing=$($group.routing) case=$($group.case) scope=$($created[0].Name)"
        Get-Content (Join-Path $created[0].FullName 'generator.log') -Tail 1
    }
} finally {$env:COLLAB_LOAD_TEST=$oldLoad;Pop-Location}
