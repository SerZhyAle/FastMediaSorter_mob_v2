#requires -Version 7.0
# Subject: scripts/utils/derive-room-schema.ps1, scripts/utils/lib/room-schema.ps1
<#
.SYNOPSIS
    S5151 - contract tests for the compile-free Room schema derivation.

.DESCRIPTION
    The oracle is the compiler itself: fixtures/ holds the watch voice-note schemas 1.json and 2.json
    as Room wrote them, and the derivation of 2 from 1 must equal the second byte for byte. The
    entity, database and migration sources are frozen here, so a later schema version in the live
    tree changes nothing. One case reads the live tree: the newest exported schema of every
    registered database must reproduce its own identity hash.

    Every sandbox lives under temp/, which owns no code domain.

.NOTES
    Exit codes:
      0 - every case passed.
      1 - a case failed.
#>
[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } } }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..' '..' '..')).Path
$command = Join-Path $repoRoot 'scripts/utils/derive-room-schema.ps1'
. (Join-Path $repoRoot 'scripts/quality/lib/room-databases.ps1')
. (Join-Path $repoRoot 'scripts/utils/lib/room-schema.ps1')

$script:failures = 0
$script:caseNo = 0
function Assert-Case([string]$Name, [bool]$Condition, [string]$Detail = '') {
    $script:caseNo++
    if ($Condition) { Write-Host ("  PASS  {0}. {1}" -f $script:caseNo, $Name) -ForegroundColor Green; return }
    Write-Host ("  FAIL  {0}. {1}" -f $script:caseNo, $Name) -ForegroundColor Red
    if ($Detail) { Write-Host "        $Detail" -ForegroundColor Red }
    $script:failures++
}

$sandboxRoot = Join-Path $repoRoot "temp/scratch/derive-room-schema-tests/$([guid]::NewGuid().ToString('N'))"
$dbDir = 'wear/src/main/java/com/sza/fastmediasorter/wear/data/db'
$schemaDir = 'wear/schemas/com.sza.fastmediasorter.wear.data.db.WearVoiceNoteDatabase'
$fixtures = Join-Path $PSScriptRoot 'fixtures'
$compiled = (Read-FmsFileDoText ((Join-Path $fixtures '2.json'))).Replace("`r`n", "`n").TrimEnd("`n")

$baseProperties = @(
    '@PrimaryKey(autoGenerate = true) val id: Long = 0L'
    'val fileName: String'
    'val absolutePath: String'
    'val createdAtMillis: Long'
    'val durationMillis: Long'
    'val sizeBytes: Long'
    'val deliveryState: String'
)
$publishedAddress = 'val publishedAddress: String? = null'
$addColumn = 'db.execSQL("ALTER TABLE voice_notes ADD COLUMN publishedAddress TEXT DEFAULT NULL")'

function New-Sandbox {
    param(
        [string[]]$Properties = ($baseProperties + $publishedAddress),
        [string[]]$Statements = @($addColumn),
        [string]$EntityArguments = 'tableName = "voice_notes"',
        [string]$RoomVersion = '2.7.0'
    )
    $box = Join-Path $sandboxRoot ([guid]::NewGuid().ToString('N'))
    foreach ($dir in $dbDir, $schemaDir, 'gradle') { New-FmsFileDoItem -ItemType Directory -Force -Path (Join-Path $box $dir) | Out-Null }
    Copy-FmsFileDoItem -Source (Join-Path $fixtures '1.json') -Destination (Join-Path $box $schemaDir) -Replace -Permanent
    Set-FmsFileDoContent -LiteralPath (Join-Path $box 'gradle/libs.versions.toml') -Value "[versions]`nandroidx-room-compiler = `"$RoomVersion`""
    Set-FmsFileDoContent -LiteralPath (Join-Path $box "$dbDir/WearVoiceNoteDatabase.kt") -Value @'
@Database(entities = [VoiceNoteEntity::class], version = 2, exportSchema = true)
abstract class WearVoiceNoteDatabase : RoomDatabase()
'@
    Set-FmsFileDoContent -LiteralPath (Join-Path $box "$dbDir/VoiceNoteEntity.kt") -Value @"
/** A comment naming class VoiceNoteEntity, with a bracket ( that must not count. */
@Entity($EntityArguments)
data class VoiceNoteEntity(
    $($Properties -join ",`n    ")
)
"@
    Set-FmsFileDoContent -LiteralPath (Join-Path $box "$dbDir/WearVoiceNoteMigrations.kt") -Value @"
object WearVoiceNoteMigrations {
    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // db.execSQL("DROP TABLE voice_notes")
            $($Statements -join "`n            ")
        }
    }
}
"@
    return $box
}

function Invoke-Derivation([string]$Box) {
    $row = Get-RoomDatabaseRegistry -RepoRoot $Box | Where-Object { $_.Key -eq 'wear-voice-note' }
    try { return [pscustomobject]@{ Code = 0; Message = ''; Result = (Get-RoomDerivedSchema -Database $row -RepoRoot $Box) } }
    catch {
        $code = if ($_.Exception.Data.Contains('RoomSchemaExit')) { [int]$_.Exception.Data['RoomSchemaExit'] } else { -1 }
        return [pscustomobject]@{ Code = $code; Message = $_.Exception.Message; Result = $null }
    }
}

function Assert-Refusal([string]$Name, [string]$Box, [int]$Code, [string]$Pattern) {
    $run = Invoke-Derivation $Box
    Assert-Case $Name ($run.Code -eq $Code -and $run.Message -match $Pattern) "expected: $Code /$Pattern/ | actual: $($run.Code) $($run.Message)"
}

try {
    $mismatched = @(foreach ($row in (Get-RoomDatabaseRegistry -RepoRoot $repoRoot)) {
            $newest = Get-FmsFileDoChildItem -LiteralPath $row.SchemaDir -Filter '*.json' -File | Sort-Object { [int]$_.BaseName } | Select-Object -Last 1
            $text = (Read-FmsFileDoText ($newest.FullName))
            if ((Get-RoomIdentityHash $text) -cne (ConvertFrom-RoomSchemaText $text).database.identityHash) { "$($row.Key)/$($newest.Name)" }
        })
    Assert-Case 'identity hash reproduces the newest exported schema of every database' ($mismatched.Count -eq 0) ($mismatched -join ', ')

    $run = Invoke-Derivation (New-Sandbox)
    Assert-Case 'the compiler-written 2.json is reproduced byte for byte' ($run.Code -eq 0 -and $run.Result.Text -ceq $compiled) $run.Message

    $properties = $baseProperties[0..4] + '@ColumnInfo(defaultValue = "none") val label: String = "none"' + $baseProperties[5..6]
    $statements = @(
        'db.execSQL("ALTER TABLE `voice_notes` ADD COLUMN `label` TEXT NOT NULL DEFAULT ''none''")'
        'db.execSQL('
        '    "CREATE UNIQUE INDEX IF NOT EXISTS `index_voice_notes_fileName` " +'
        '        "ON `voice_notes` (`fileName`)"'
        ')'
        'db.execSQL("UPDATE voice_notes SET label = fileName")'
    )
    $run = Invoke-Derivation (New-Sandbox -Properties $properties -Statements $statements -EntityArguments 'tableName = "voice_notes", indices = [Index(value = ["fileName"], unique = true)]')
    $table = if ($run.Result) { (ConvertFrom-RoomSchemaText $run.Result.Text).database.entities[0] } else { $null }
    Assert-Case 'a column is seated in declaration order in fields and createSql' ($null -ne $table -and
        $table.fields[5].columnName -ceq 'label' -and $table.fields[5].defaultValue -ceq "'none'" -and
        $table.createSql.Contains("``durationMillis`` INTEGER NOT NULL, ``label`` TEXT NOT NULL DEFAULT 'none', ``sizeBytes``")) $run.Message
    Assert-Case 'a first index lands after primaryKey with Room''s createSql' ($null -ne $table -and
        (@($table.PSObject.Properties.Name) -join ',') -ceq 'tableName,createSql,fields,primaryKey,indices' -and
        $table.indices[0].createSql -ceq 'CREATE UNIQUE INDEX IF NOT EXISTS `index_voice_notes_fileName` ON `${TABLE_NAME}` (`fileName`)') $run.Message
    Assert-Case 'the written identity hash matches the written entities' ($null -ne $run.Result -and
        (Get-RoomIdentityHash $run.Result.Text) -ceq $run.Result.IdentityHash -and
        ([regex]::Matches($run.Result.Text, $run.Result.IdentityHash)).Count -eq 2) $run.Message

    Assert-Refusal 'a column spelled differently from its entity is refused (S2251)' (New-Sandbox -Statements 'db.execSQL("ALTER TABLE voice_notes ADD COLUMN published_address TEXT")') 1 'declares no such column'
    Assert-Refusal 'NOT NULL without DEFAULT is refused' (New-Sandbox -Properties ($baseProperties + 'val publishedAddress: String') -Statements 'db.execSQL("ALTER TABLE voice_notes ADD COLUMN publishedAddress TEXT NOT NULL")') 1 'no DEFAULT'
    Assert-Refusal 'an entity default the SQL does not write is refused' (New-Sandbox -Properties ($baseProperties + '@ColumnInfo(defaultValue = "x") val publishedAddress: String? = null')) 1 'default differs'
    Assert-Refusal 'an entity column no migration adds is refused' (New-Sandbox -Properties ($baseProperties + $publishedAddress + 'val forgotten: Int = 0')) 1 'columns differ'
    Assert-Refusal 'an entity index no migration creates is refused' (New-Sandbox -EntityArguments 'tableName = "voice_notes", indices = [Index("fileName")]') 1 'indices differ'
    Assert-Refusal 'a table statement cannot be derived' (New-Sandbox -Statements $addColumn, 'db.execSQL("CREATE TABLE extra (id INTEGER)")') 2 'unsupported schema statement'
    Assert-Refusal 'SQL held in a variable cannot be derived' (New-Sandbox -Statements 'db.execSQL(statement)') 2 'not one string literal'
    Assert-Refusal 'an unproven Room line is refused' (New-Sandbox -RoomVersion '2.8.0') 2 'outside the proven'

    $box = New-Sandbox
    $target = Join-Path $box "$schemaDir/2.json"
    $pwsh = (Get-Process -Id $PID).Path
    $arguments = @('-NoProfile', '-File', $command, '-RepoRoot', $box, '-Database', 'wear-voice-note')
    $out = & $pwsh @arguments 2>&1
    Assert-Case 'the command writes the compiler-identical file' ($LASTEXITCODE -eq 0 -and (Read-FmsFileDoText ($target)) -ceq $compiled) ($out -join ' ')
    Set-FmsFileDoContent -LiteralPath $target -Value $compiled.Replace('"version": 2', '"version": 3')
    $out = & $pwsh @arguments -Check 2>&1
    Assert-Case '-Check fails on a differing file' ($LASTEXITCODE -eq 1) ($out -join ' ')
    $out = & $pwsh @arguments 2>&1
    Assert-Case 'a differing file is not replaced without -Overwrite' ($LASTEXITCODE -eq 1 -and (Read-FmsFileDoText ($target)).Contains('"version": 3')) ($out -join ' ')
}
finally {
    if (Test-FmsFileDoPath -LiteralPath $sandboxRoot) { Remove-FmsFileDoItem -Path $sandboxRoot -Permanent }
}

$verdict = if ($script:failures -gt 0) { 'FAIL' } else { 'PASS' }
Write-Host "derive-room-schema.tests: $verdict (run=$($script:caseNo) skipped=0 failed=$($script:failures))"
exit ([int]($script:failures -gt 0))
