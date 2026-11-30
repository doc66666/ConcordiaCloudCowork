param(
    [string]$Maven = 'D:/apache-maven-3.9.12/bin/mvn.cmd',
    [string]$Repository = 'D:/apache-maven-3.9.12/mvn_repo',
    [string]$Node = 'D:/nodejs/node.exe',
    [int]$Repeats = 3,
    [int]$Seconds = 20,
    [string]$Cases = 'hot32-200,hot100-100,spread32-200'
)
$ErrorActionPreference='Stop'
$module=[IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../../collaboration-service'))
$runs=[Collections.Generic.List[object]]::new()
$groups=@(
    @{routing='spread';wake='false'},@{routing='affinity';wake='false'},
    @{routing='spread';wake='true'},@{routing='affinity';wake='true'}
)
Push-Location $module
$oldLoad=$env:COLLAB_LOAD_TEST
try {
    $env:COLLAB_LOAD_TEST='true'
    for($repeat=0;$repeat -lt $Repeats;$repeat++) {
        # Rotate group order to expose ordering/host-drift effects instead of always favoring the last group.
        for($offset=0;$offset -lt $groups.Count;$offset++) {
            $group=$groups[($offset+$repeat)%$groups.Count]
            $before=@(Get-ChildItem target/cluster-load -Directory | ForEach-Object Name)
            & $Maven -o "-Dmaven.repo.local=$Repository" '-Dtest=DocumentClusterLoadTest' "-Dbenchmark.node=$Node" `
                "-Dload.routing=$($group.routing)" "-Dload.wakeup=$($group.wake)" "-Dload.cases=$Cases" `
                "-Dload.seconds=$Seconds" '-Dload.mixed=true' test
            if($LASTEXITCODE -ne 0) {throw 'Harness/verification failed; preserve report before continuing'}
            $created=@(Get-ChildItem target/cluster-load -Directory | Where-Object {$_.Name -notin $before})
            if($created.Count -ne 1) {throw 'Ambiguous run directory'}
            & $Node ../yjs-codec/scripts/summarize-load.mjs $created[0].FullName | Out-Null
            if($LASTEXITCODE -ne 0) {throw 'Summary failed'}
            $runs.Add(@{repeat=$repeat+1;routing=$group.routing;wakeup=$group.wake;directory=$created[0].FullName})
            $runs | ConvertTo-Json -Depth 8 | Set-Content -Encoding utf8 target/affinity-experiment-runs.json
            Write-Host "EXPERIMENT_PROGRESS repeat=$($repeat+1) routing=$($group.routing) wake=$($group.wake) scope=$($created[0].Name)"
        }
    }
} finally {$env:COLLAB_LOAD_TEST=$oldLoad;Pop-Location}
