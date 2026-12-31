#requires -Version 7.0
<#
.SYNOPSIS
    Dot-source library: derive the next exported Room schema from the previous one without a compile.

.DESCRIPTION
    S5151. The exported schema `<module>/schemas/<db-fqcn>/<version>.json` is written only by a compile,
    and a compile is release-tier. This library derives version N from three things already on disk:
    the exported schema N-1, the SQL of the one migration hop N-1 -> N, and the entity sources.

    The ENTITY is the source of every attribute of a new column or index, and the migration SQL has to
    agree with it. A schema derived from the SQL alone would make the schema-conformance gate compare
    the SQL with itself and hide the S2251 defect class (a column spelled differently from its entity).

    Only additive changes are derived: ALTER TABLE .. ADD COLUMN, CREATE [UNIQUE] INDEX on an existing
    table, and data statements. Anything else is refused, and so is a derived schema whose columns or
    indices differ from what any entity declares. Primary keys and foreign keys of existing tables are
    carried over unchecked: SQLite cannot change them without a table rebuild, which is refused.

    The identity hash is Room's SchemaIdentityKey, read from the room-compiler 2.7.0 bytecode.

.NOTES
    Exit codes (CLAUDE.md Rule 7):
      0  dot-sourced successfully (no command-line interface; the command is derive-room-schema.ps1).
      2  invoked as a script instead of being dot-sourced.

    A refusal is thrown as an exception whose Data['RoomSchemaExit'] is 1 (the sources disagree) or
    2 (this derivation cannot prove the answer).
#>

$fmsGuard = "$PSScriptRoot/../filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Get-FmsFileDoContent -Value Get-Content; function Read-FmsFileDoText { param([string]$Path,[Text.Encoding]$Encoding) if ($Encoding) { [IO.File]::ReadAllText($Path,$Encoding) } else { [IO.File]::ReadAllText($Path) } } }

. (Join-Path $PSScriptRoot '..\filedo-cli.ps1')

if ($MyInvocation.InvocationName -ne '.') {
    $roomSchemaGuardMessage = @(
        'room-schema.ps1 is a dot-source library and has no command-line interface.',
        'The command is: pwsh -NoProfile -File scripts/utils/derive-room-schema.ps1'
    ) -join [Environment]::NewLine
    Write-Error $roomSchemaGuardMessage -ErrorAction Continue
    exit 2
}

# The Room line the identity-hash algorithm was proven against. A bump refuses until re-proven.
$Script:RoomSchemaProvenLine = '2.7.'

$Script:RoomPrimitiveAffinity = @{
    String = 'TEXT'; Int = 'INTEGER'; Long = 'INTEGER'; Short = 'INTEGER'; Byte = 'INTEGER'
    Boolean = 'INTEGER'; Char = 'INTEGER'; Double = 'REAL'; Float = 'REAL'; ByteArray = 'BLOB'
}

$Script:KotlinLiteralPattern = '"""[\s\S]*?"""|"(?:\\.|[^"\\\r\n])*"|''(?:\\.|[^''\\\r\n])*'''

function Stop-RoomSchema([int]$ExitCode, [string]$Message) {
    $refusal = [System.InvalidOperationException]::new($Message)
    $refusal.Data['RoomSchemaExit'] = $ExitCode
    throw $refusal
}

function Get-RoomJsonMember($Node, [string]$Name, $Default = $null) {
    if ($null -ne $Node -and $Node.PSObject.Properties.Name -contains $Name) { return $Node.$Name }
    return $Default
}

function ConvertFrom-RoomSchemaText([string]$Text) {
    return $Text | ConvertFrom-Json -DateKind String
}

# ---- identity hash ----------------------------------------------------------------------

function Get-RoomDigest([string[]]$Parts) {
    $joined = (@($Parts) | ForEach-Object { "$_`?:?" }) -join ''
    $bytes = [System.Security.Cryptography.MD5]::HashData([System.Text.Encoding]::UTF8.GetBytes($joined))
    return [System.Convert]::ToHexString($bytes).ToLowerInvariant()
}

# Ordinal comparison of the lowercased keys. Sort-Object is culture-sensitive and OrdinalIgnoreCase
# compares uppercase, and both order an underscore differently from Room.
function Get-RoomSortedKey([string[]]$Keys) {
    $list = [System.Collections.Generic.List[string]]::new()
    foreach ($key in @($Keys)) { if ($key) { $list.Add($key) } }
    $list.Sort([System.Comparison[string]] {
            param($left, $right)
            [string]::CompareOrdinal($left.ToLowerInvariant(), $right.ToLowerInvariant())
        })
    return , $list.ToArray()
}

function ConvertTo-RoomFlag($Value) {
    if ($Value) { return 'true' }
    return 'false'
}

function Get-RoomFieldKey($Field) {
    $affinity = Get-RoomJsonMember $Field 'affinity' 'TEXT'
    $key = '{0}-{1}-{2}' -f $Field.columnName, $affinity, (ConvertTo-RoomFlag (Get-RoomJsonMember $Field 'notNull' $false))
    $default = Get-RoomJsonMember $Field 'defaultValue'
    if ($null -ne $default) { $key += "-defaultValue=$default" }
    return $key
}

function Get-RoomIndexKey($Index) {
    $key = '{0}-{1}-{2}' -f (ConvertTo-RoomFlag $Index.unique), $Index.name, (@($Index.columnNames) -join ',')
    $orders = @(Get-RoomJsonMember $Index 'orders' @())
    if ($orders.Count -gt 0) { $key += '-' + ($orders -join ',') }
    return $key
}

function Get-RoomForeignKeyKey($ForeignKey) {
    return @($ForeignKey.table, (@($ForeignKey.referencedColumns) -join ','), (@($ForeignKey.columns) -join ','),
        $ForeignKey.onDelete, $ForeignKey.onUpdate, 'false') -join '-'
}

function Get-RoomEntityKey($Entity) {
    $fields = Get-RoomSortedKey @(@($Entity.fields) | ForEach-Object { Get-RoomFieldKey $_ })
    $fts = Get-RoomJsonMember $Entity 'ftsVersion'
    if ($null -ne $fts) {
        $options = $Entity.ftsOptions
        $optionsKey = Get-RoomDigest @(
            $options.tokenizer
            (@($options.tokenizerArgs) -join ',')
            (Get-RoomJsonMember $options 'contentTable' '')
            $options.languageIdColumnName
            $options.matchInfo
            (@($options.notIndexedColumns) -join ',')
            (@($options.prefixSizes) -join ',')
            $options.preferredOrder
        )
        return Get-RoomDigest (@($Entity.tableName) + $fields + @($fts, $optionsKey))
    }
    $primary = '{0}-[{1}]' -f (ConvertTo-RoomFlag $Entity.primaryKey.autoGenerate), (@($Entity.primaryKey.columnNames) -join ', ')
    $indices = Get-RoomSortedKey @(@(Get-RoomJsonMember $Entity 'indices' @()) | ForEach-Object { Get-RoomIndexKey $_ })
    $foreign = Get-RoomSortedKey @(@(Get-RoomJsonMember $Entity 'foreignKeys' @()) | ForEach-Object { Get-RoomForeignKeyKey $_ })
    return Get-RoomDigest (@($Entity.tableName, $primary) + $fields + $indices + $foreign)
}

function Get-RoomIdentityHash {
    <#
    .SYNOPSIS
        Room's identity hash of an exported schema, recomputed from its entities.
    #>
    param([Parameter(Mandatory)][string]$SchemaText)

    $database = (ConvertFrom-RoomSchemaText $SchemaText).database
    if (@(Get-RoomJsonMember $database 'views' @()).Count -gt 0) {
        Stop-RoomSchema 2 'the schema declares database views, which this derivation does not hash'
    }
    $keys = Get-RoomSortedKey @(@($database.entities) | ForEach-Object { Get-RoomEntityKey $_ })
    return Get-RoomDigest $keys
}

# ---- Kotlin source ----------------------------------------------------------------------

function Remove-KotlinComment([string]$Text) {
    $pattern = "(?<literal>$($Script:KotlinLiteralPattern))|//[^\r\n]*|/\*[\s\S]*?\*/"
    return [regex]::Replace($Text, $pattern, { param($m) if ($m.Groups['literal'].Success) { $m.Value } else { ' ' } })
}

# The text between the bracket at $OpenIndex and its partner. Literals are consumed as tokens, so a
# bracket or comma inside a string never counts.
function Get-BalancedBody([string]$Text, [int]$OpenIndex) {
    $tokens = [regex]::new("$($Script:KotlinLiteralPattern)|[()\[\]{}]")
    $depth = 0
    foreach ($token in $tokens.Matches($Text, $OpenIndex)) {
        if ($token.Value -in '(', '[', '{') { $depth++ }
        elseif ($token.Value -in ')', ']', '}') {
            $depth--
            if ($depth -eq 0) { return $Text.Substring($OpenIndex + 1, $token.Index - $OpenIndex - 1) }
        }
    }
    Stop-RoomSchema 2 'unbalanced brackets in a parsed source'
}

# -Raw keeps every part's own spacing, so the parts joined by ',' are the input again.
function Split-TopLevel([string]$Text, [switch]$Raw) {
    $tokens = [regex]::new("$($Script:KotlinLiteralPattern)|[()\[\]{},]")
    $depth = 0
    $last = 0
    $parts = [System.Collections.Generic.List[string]]::new()
    foreach ($token in $tokens.Matches($Text)) {
        if ($token.Value -in '(', '[', '{') { $depth++ }
        elseif ($token.Value -in ')', ']', '}') { $depth-- }
        elseif ($token.Value -eq ',' -and $depth -eq 0) {
            $parts.Add($Text.Substring($last, $token.Index - $last))
            $last = $token.Index + 1
        }
    }
    $parts.Add($Text.Substring($last))
    if ($Raw) { return , $parts.ToArray() }
    return , @($parts | ForEach-Object { $_.Trim() } | Where-Object { $_ })
}

function ConvertFrom-KotlinEscape([string]$Value) { return [regex]::Replace($Value, '\\(.)', '$1') }

# A named annotation argument that must be a string literal; a constant reference cannot be resolved.
function Get-KotlinStringArgument([string]$Body, [string]$Name) {
    $match = [regex]::Match($Body, "\b$Name\s*=\s*(?:`"(?<v>(?:\\.|[^`"\\])*)`"|(?<other>[^,\s]+))")
    if (-not $match.Success) { return $null }
    if ($match.Groups['other'].Success) {
        if ($match.Groups['other'].Value -eq 'ColumnInfo.VALUE_UNSPECIFIED') { return $null }
        Stop-RoomSchema 2 "annotation argument '$Name' is not a string literal: $($match.Groups['other'].Value)"
    }
    return ConvertFrom-KotlinEscape $match.Groups['v'].Value
}

function Find-KotlinClassSource([string]$ClassName, [string]$PreferredDir, [string]$ModuleSourceDir) {
    $declares = "\b(?:class|object)\s+$ClassName\b"
    $paths = @(Join-Path $PreferredDir "$ClassName.kt" | Where-Object { Test-FmsFileDoPath -LiteralPath $_ })
    $paths += @(Get-FmsFileDoChildItem -LiteralPath $PreferredDir -Filter '*.kt' -File | ForEach-Object FullName)
    foreach ($path in $paths) {
        $text = (Read-FmsFileDoText ($path))
        if ($text -cnotmatch $declares) { continue }
        $code = Remove-KotlinComment $text
        if ($code -cmatch $declares) { return $code }
    }
    foreach ($file in @(Get-FmsFileDoChildItem -LiteralPath $ModuleSourceDir -Filter "$ClassName.kt" -File -Recurse)) {
        $code = Remove-KotlinComment ((Read-FmsFileDoText ($file.FullName)))
        if ($code -cmatch $declares) { return $code }
    }
    Stop-RoomSchema 2 "no source file declares $ClassName"
}

function Read-RoomEntity([string]$ClassName, [string]$Text, [hashtable]$Converters) {
    $class = [regex]::Match($Text, "\bclass\s+$ClassName\b")
    $entityAt = $Text.Substring(0, $class.Index).LastIndexOf('@Entity')
    if ($entityAt -lt 0) { Stop-RoomSchema 2 "$ClassName carries no @Entity annotation" }

    $annotation = ''
    if ($Text.Substring($entityAt + '@Entity'.Length) -match '^\s*\(') {
        $annotation = Get-BalancedBody $Text $Text.IndexOf('(', $entityAt)
    }
    $tableName = Get-KotlinStringArgument $annotation 'tableName'
    if (-not $tableName) { $tableName = $ClassName }

    $segments = [System.Collections.Generic.List[string]]::new()
    foreach ($part in (Split-TopLevel (Get-BalancedBody $Text $Text.IndexOf('(', $class.Index)))) {
        # A comma inside a generic type argument splits one property in two; glue it back.
        if ($segments.Count -gt 0 -and $part -cnotmatch '\b(val|var)\s+`?\w+`?\s*:') {
            $segments[$segments.Count - 1] += ", $part"
        }
        else { $segments.Add($part) }
    }

    $properties = [System.Collections.Generic.List[object]]::new()
    $indices = [System.Collections.Generic.List[object]]::new()
    foreach ($segment in $segments) {
        if ($segment -cmatch '@(?:\w+:)?Ignore\b') { continue }
        if ($segment -cmatch '@(?:\w+:)?(Embedded|Relation)\b') { Stop-RoomSchema 2 "$ClassName uses @$($Matches[1]), which this derivation does not expand" }
        $property = [regex]::Match($segment, '\b(?:val|var)\s+`?(?<name>\w+)`?\s*:\s*(?<type>[\w.]+)(?<generic><[^=]*>)?\s*(?<nullable>\?)?')
        if (-not $property.Success) { Stop-RoomSchema 2 "$ClassName has a constructor parameter this derivation cannot read: $segment" }

        $name = $property.Groups['name'].Value
        $type = $property.Groups['type'].Value
        $column = $name
        $default = $null
        $affinity = $null
        if ($Script:RoomPrimitiveAffinity.ContainsKey($type)) { $affinity = $Script:RoomPrimitiveAffinity[$type] }
        elseif ($Converters.ContainsKey($type)) { $affinity = $Converters[$type] }

        $indexed = $false
        $info = [regex]::Match($segment, '@(?:\w+:)?ColumnInfo\s*\(')
        if ($info.Success) {
            $body = Get-BalancedBody $segment ($info.Index + $info.Length - 1)
            $declared = Get-KotlinStringArgument $body 'name'
            if ($declared) { $column = $declared }
            $default = Get-KotlinStringArgument $body 'defaultValue'
            if ($body -cmatch '\btypeAffinity\s*=\s*ColumnInfo\.(TEXT|INTEGER|REAL|BLOB)\b') { $affinity = $Matches[1] }
            $indexed = $body -cmatch '\bindex\s*=\s*true\b'
        }
        $properties.Add([pscustomobject]@{
                FieldPath = $name; Column = $column; Type = $type; Affinity = $affinity
                NotNull = -not $property.Groups['nullable'].Success; Default = $default
            })
        if ($indexed) {
            $indices.Add([pscustomobject]@{ Name = "index_${tableName}_$column"; Unique = $false; Columns = @($column) })
        }
    }

    $list = [regex]::Match($annotation, '\bindices\s*=\s*(\[|arrayOf\s*\()')
    if ($list.Success) {
        $body = Get-BalancedBody $annotation ($list.Index + $list.Length - 1)
        foreach ($entry in [regex]::Matches($body, '\bIndex\s*\(')) {
            $index = Get-BalancedBody $body ($entry.Index + $entry.Length - 1)
            if ($index -cmatch '\borders\s*=') { Stop-RoomSchema 2 "$ClassName declares an ordered index, which this derivation does not write" }
            $name = Get-KotlinStringArgument $index 'name'
            $columns = @([regex]::Matches(($index -creplace '\bname\s*=\s*"[^"]*"', ''), '"([^"]+)"') | ForEach-Object { $_.Groups[1].Value })
            if ($columns.Count -eq 0) { Stop-RoomSchema 2 "$ClassName declares an index whose columns are not string literals" }
            if (-not $name) { $name = "index_${tableName}_$($columns -join '_')" }
            $indices.Add([pscustomobject]@{ Name = $name; Unique = ($index -cmatch '\bunique\s*=\s*true\b'); Columns = $columns })
        }
    }

    return [pscustomobject]@{ ClassName = $ClassName; TableName = $tableName; Properties = $properties.ToArray(); Indices = $indices.ToArray() }
}

function Read-RoomDatabaseSource($Database, [string]$RepoRoot) {
    $moduleSource = Join-Path $RepoRoot "$($Database.Module)/src/main/java"
    $text = Remove-KotlinComment (Get-FmsFileDoContent -LiteralPath $Database.DatabaseClassPath -Raw)
    $open = [regex]::Match($text, '@Database\s*\(')
    if (-not $open.Success) { Stop-RoomSchema 2 "$($Database.DatabaseClassFile) carries no @Database annotation" }
    $annotation = Get-BalancedBody $text ($open.Index + $open.Length - 1)

    if ($annotation -cmatch '\bviews\s*=') { Stop-RoomSchema 2 'the database declares views, which this derivation does not hash' }
    $version = [regex]::Match($annotation, '\bversion\s*=\s*(\d+)')
    if (-not $version.Success) { Stop-RoomSchema 2 "$($Database.DatabaseClassFile) declares no literal 'version = N'" }
    $list = [regex]::Match($annotation, '\bentities\s*=\s*(\[|arrayOf\s*\()')
    if (-not $list.Success) { Stop-RoomSchema 2 "$($Database.DatabaseClassFile) declares no entities list" }
    $entityNames = @([regex]::Matches((Get-BalancedBody $annotation ($list.Index + $list.Length - 1)), '(\w+)\s*::\s*class') |
            ForEach-Object { $_.Groups[1].Value })

    $converters = @{}
    foreach ($declaration in [regex]::Matches($text, '@TypeConverters\s*\(')) {
        $body = Get-BalancedBody $text ($declaration.Index + $declaration.Length - 1)
        foreach ($reference in [regex]::Matches($body, '(\w+)\s*::\s*class')) {
            $source = Find-KotlinClassSource $reference.Groups[1].Value $Database.MigrationDir $moduleSource
            foreach ($function in [regex]::Matches($source, '@TypeConverter\s+fun\s+\w+\s*\(\s*\w+\s*:\s*(?<in>[\w.]+)\??\s*\)\s*:\s*(?<out>\w+)')) {
                $in = $function.Groups['in'].Value
                $out = $function.Groups['out'].Value
                if ($Script:RoomPrimitiveAffinity.ContainsKey($out) -and -not $Script:RoomPrimitiveAffinity.ContainsKey($in)) {
                    $converters[$in] = $Script:RoomPrimitiveAffinity[$out]
                }
            }
        }
    }

    $entities = @(foreach ($name in $entityNames) {
            Read-RoomEntity $name (Find-KotlinClassSource $name $Database.MigrationDir $moduleSource) $converters
        })
    return [pscustomobject]@{ Version = [int]$version.Groups[1].Value; Entities = $entities }
}

# ---- migration SQL ----------------------------------------------------------------------

function ConvertTo-RoomComparableDefault($Value) {
    if ($null -eq $Value) { return $null }
    $text = ([string]$Value).Trim()
    while ($text.Length -gt 1 -and $text.StartsWith('(') -and $text.EndsWith(')')) { $text = $text.Substring(1, $text.Length - 2).Trim() }
    if ($text -ieq 'NULL') { return 'NULL' }
    return $text
}

# Room writes a bare TEXT default quoted: @ColumnInfo(defaultValue = "NONE") exports as 'NONE'.
function ConvertTo-RoomSchemaDefault($Raw, [string]$Affinity) {
    if ($null -eq $Raw) { return $null }
    if ($Affinity -ne 'TEXT') { return $Raw }
    if ($Raw -ieq 'NULL' -or $Raw.StartsWith("'") -or $Raw.StartsWith('(') -or $Raw -cmatch '^CURRENT_(TIMESTAMP|DATE|TIME)$') { return $Raw }
    return "'$Raw'"
}

function Get-RoomMigrationChange([string]$HopText) {
    $code = Remove-KotlinComment $HopText
    foreach ($call in [regex]::Matches($code, '(?<!fun\s+)\bexecSQL\s*\(')) {
        $argument = (Split-TopLevel (Get-BalancedBody $code ($call.Index + $call.Length - 1)))[0]
        $literal = [regex]::Match($argument, '^(?:"""(?<raw>[\s\S]*?)"""(?:\s*\.\s*trim(?:Indent|Margin)\s*\(\s*\))?|"(?<plain>(?:\\.|[^"\\])*)")$')
        if (-not $literal.Success) { Stop-RoomSchema 2 "an execSQL argument is not one string literal: $argument" }
        $sql = if ($literal.Groups['raw'].Success) { $literal.Groups['raw'].Value } else { ConvertFrom-KotlinEscape $literal.Groups['plain'].Value }
        $sql = ($sql -replace '\s+', ' ').Trim().TrimEnd(';').Trim()

        if ($sql -match '^(UPDATE|INSERT|DELETE|REPLACE|PRAGMA)\b') { continue }
        if ($argument -cmatch '(?<!\\)\$[\w{]') { Stop-RoomSchema 2 "a schema statement is built from a string template: $argument" }

        $column = [regex]::Match($sql, '(?i)^ALTER TABLE `?(?<t>\w+)`? ADD (?:COLUMN )?`?(?<c>\w+)`? (?<type>TEXT|INTEGER|REAL|BLOB)(?<rest>.*)$')
        if ($column.Success) {
            $rest = $column.Groups['rest'].Value
            $default = [regex]::Match($rest, "(?i)\bDEFAULT (?<d>'(?:[^']|'')*'|\([^()]*\)|[^\s]+)")
            $defaultValue = $null
            if ($default.Success) {
                $defaultValue = $default.Groups['d'].Value
                $rest = $rest.Remove($default.Index, $default.Length)
            }
            $notNull = $rest -match '(?i)\bNOT NULL\b'
            if (($rest -replace '(?i)\bNOT NULL\b', '').Trim()) { Stop-RoomSchema 2 "unsupported column clause in: $sql" }
            [pscustomobject]@{
                Kind = 'column'; Table = $column.Groups['t'].Value; Name = $column.Groups['c'].Value
                Affinity = $column.Groups['type'].Value.ToUpperInvariant(); NotNull = $notNull; Default = $defaultValue
            }
            continue
        }

        $index = [regex]::Match($sql, '(?i)^CREATE (?<u>UNIQUE )?INDEX (?:IF NOT EXISTS )?`?(?<i>\w+)`? ON `?(?<t>\w+)`? ?\((?<cols>[^()]*)\)$')
        if ($index.Success) {
            $columns = @(foreach ($item in $index.Groups['cols'].Value -split ',') {
                    if ($item.Trim() -notmatch '^`?(\w+)`?$') { Stop-RoomSchema 2 "unsupported index column in: $sql" }
                    $Matches[1]
                })
            [pscustomobject]@{
                Kind = 'index'; Table = $index.Groups['t'].Value; Name = $index.Groups['i'].Value
                Unique = $index.Groups['u'].Success; Columns = $columns
            }
            continue
        }

        Stop-RoomSchema 2 "unsupported schema statement (only ADD COLUMN and CREATE INDEX are derived): $sql"
    }
}

# ---- applying a change ------------------------------------------------------------------

function Add-RoomColumn($Table, $Source, $Change) {
    $label = "$($Change.Table).$($Change.Name)"
    if (@($Table.fields | Where-Object { $_.columnName -ceq $Change.Name }).Count -gt 0) { Stop-RoomSchema 1 "$label already exists in the previous schema" }
    if ($null -ne (Get-RoomJsonMember $Table 'ftsVersion')) { Stop-RoomSchema 2 "$label alters an FTS table" }
    $property = $Source.Properties | Where-Object { $_.Column -ceq $Change.Name } | Select-Object -First 1
    if ($null -eq $property) { Stop-RoomSchema 1 "$label is added by the migration, but $($Source.ClassName) declares no such column" }
    if (-not $property.Affinity) { Stop-RoomSchema 2 "$label has Kotlin type $($property.Type), whose column affinity cannot be resolved" }
    if ($property.Affinity -cne $Change.Affinity) { Stop-RoomSchema 1 "$label is $($Change.Affinity) in the SQL and $($property.Affinity) in $($Source.ClassName)" }
    if ($property.NotNull -ne $Change.NotNull) { Stop-RoomSchema 1 "$label nullability differs: SQL NOT NULL=$($Change.NotNull), entity non-null=$($property.NotNull)" }
    if ($Change.NotNull -and $null -eq $Change.Default) { Stop-RoomSchema 1 "$label is NOT NULL with no DEFAULT in the SQL" }
    $default = ConvertTo-RoomSchemaDefault $property.Default $property.Affinity
    if ($null -ne $default -and (ConvertTo-RoomComparableDefault $default) -cne (ConvertTo-RoomComparableDefault $Change.Default)) {
        Stop-RoomSchema 1 "$label default differs: entity declares $default, SQL writes $($Change.Default ?? '<none>')"
    }

    $definition = "``$($property.Column)`` $($property.Affinity)"
    if ($property.NotNull) { $definition += ' NOT NULL' }
    if ($null -ne $default) { $definition += " DEFAULT $default" }
    $field = [ordered]@{ fieldPath = $property.FieldPath; columnName = $property.Column; affinity = $property.Affinity }
    if ($property.NotNull) { $field.notNull = $true }
    if ($null -ne $default) { $field.defaultValue = $default }

    # Room lists columns in declaration order: seat the new one after the nearest earlier property
    # that already has a column.
    $fields = [System.Collections.Generic.List[object]]::new([object[]]@($Table.fields))
    $at = 0
    $previous = $null
    foreach ($candidate in $Source.Properties) {
        if ($candidate.Column -ceq $Change.Name) { break }
        for ($i = 0; $i -lt $fields.Count; $i++) {
            if ($fields[$i].columnName -ceq $candidate.Column) { $at = $i + 1; $previous = $candidate.Column }
        }
    }
    $fields.Insert($at, [pscustomobject]$field)
    $Table.fields = $fields.ToArray()

    $sql = [regex]::Match($Table.createSql, '^(?<head>[^(]*\()(?<body>.*)\)$')
    if (-not $sql.Success) { Stop-RoomSchema 2 "createSql of $($Change.Table) is not one parenthesised column list" }
    $parts = [System.Collections.Generic.List[string]]::new([string[]](Split-TopLevel $sql.Groups['body'].Value -Raw))
    $position = 0
    if ($previous) {
        for ($i = 0; $i -lt $parts.Count; $i++) {
            if ($parts[$i].TrimStart().StartsWith("``$previous`` ", [System.StringComparison]::Ordinal)) { $position = $i + 1 }
        }
        if ($position -eq 0) { Stop-RoomSchema 2 "createSql of $($Change.Table) has no definition of column $previous" }
        $parts.Insert($position, " $definition")
    }
    else {
        $parts[0] = " $($parts[0])"
        $parts.Insert(0, $definition)
    }
    $Table.createSql = $sql.Groups['head'].Value + ($parts -join ',') + ')'
}

# Returns the table: an entity without indices has no `indices` member, and adding one rebuilds it
# so the member lands where Room writes it, after primaryKey.
function Add-RoomIndex($Table, $Source, $Change) {
    $existing = @(Get-RoomJsonMember $Table 'indices' @())
    if (@($existing | Where-Object { $_.name -ceq $Change.Name }).Count -gt 0) { Stop-RoomSchema 1 "index $($Change.Name) already exists in the previous schema" }
    $declared = $Source.Indices | Where-Object { $_.Name -ceq $Change.Name } | Select-Object -First 1
    if ($null -eq $declared) { Stop-RoomSchema 1 "index $($Change.Name) is created by the migration, but $($Source.ClassName) declares no such index" }
    if ($declared.Unique -ne $Change.Unique -or ($declared.Columns -join ',') -cne ($Change.Columns -join ',')) {
        Stop-RoomSchema 1 "index $($Change.Name) differs between the SQL and $($Source.ClassName) (unique or column list)"
    }

    $unique = if ($declared.Unique) { 'UNIQUE ' } else { '' }
    $columnList = (@($declared.Columns) | ForEach-Object { "``$_``" }) -join ', '
    $index = [pscustomobject][ordered]@{
        name = $declared.Name; unique = $declared.Unique; columnNames = @($declared.Columns); orders = @()
        createSql = "CREATE ${unique}INDEX IF NOT EXISTS ``$($declared.Name)`` ON ```${TABLE_NAME}`` ($columnList)"
    }
    $list = [System.Collections.Generic.List[object]]::new([object[]]$existing)
    $at = 0
    foreach ($candidate in $Source.Indices) {
        if ($candidate.Name -ceq $Change.Name) { break }
        for ($i = 0; $i -lt $list.Count; $i++) { if ($list[$i].name -ceq $candidate.Name) { $at = $i + 1 } }
    }
    $list.Insert($at, $index)
    if ($Table.PSObject.Properties.Name -contains 'indices') {
        $Table.indices = $list.ToArray()
        return $Table
    }
    $rebuilt = [ordered]@{}
    foreach ($member in $Table.PSObject.Properties) {
        $rebuilt[$member.Name] = $member.Value
        if ($member.Name -eq 'primaryKey') { $rebuilt['indices'] = $list.ToArray() }
    }
    return [pscustomobject]$rebuilt
}

# Every entity against the derived schema: a change the migration does not carry must not get a schema.
function Get-RoomCoverageGap($Schema, $Entities) {
    $tables = @($Schema.database.entities)
    foreach ($table in $tables) {
        if (@($Entities | Where-Object { $_.TableName -ceq $table.tableName }).Count -eq 0) { "table $($table.tableName) has no entity in the database class" }
    }
    foreach ($entity in $Entities) {
        $table = $tables | Where-Object { $_.tableName -ceq $entity.TableName } | Select-Object -First 1
        if ($null -eq $table) { "$($entity.ClassName): table $($entity.TableName) is created by no derived statement"; continue }
        $expected = @($entity.Properties | ForEach-Object { $_.Column }) -join ', '
        $actual = @($table.fields | ForEach-Object { $_.columnName }) -join ', '
        if ($expected -cne $actual) { "$($entity.TableName) columns differ - entity: $expected | schema: $actual"; continue }
        foreach ($property in $entity.Properties) {
            $field = $table.fields | Where-Object { $_.columnName -ceq $property.Column } | Select-Object -First 1
            $label = "$($entity.TableName).$($property.Column)"
            if ($property.NotNull -ne [bool](Get-RoomJsonMember $field 'notNull' $false)) { "$label nullability differs from the entity" }
            if ($property.Affinity -and $property.Affinity -cne $field.affinity) { "$label affinity differs - entity: $($property.Affinity) | schema: $($field.affinity)" }
            $default = ConvertTo-RoomSchemaDefault $property.Default $field.affinity
            if ([string](Get-RoomJsonMember $field 'defaultValue') -cne [string]$default) { "$label default differs - entity: $default | schema: $(Get-RoomJsonMember $field 'defaultValue')" }
        }
        $declared = @($entity.Indices | ForEach-Object { '{0}:{1}:{2}' -f $_.Name, $_.Unique, ($_.Columns -join ',') } | Sort-Object) -join '; '
        $written = @(@(Get-RoomJsonMember $table 'indices' @()) | ForEach-Object { '{0}:{1}:{2}' -f $_.name, [bool]$_.unique, (@($_.columnNames) -join ',') } | Sort-Object) -join '; '
        if ($declared -cne $written) { "$($entity.TableName) indices differ - entity: $declared | schema: $written" }
    }
}

function Get-RoomDerivedSchema {
    <#
    .SYNOPSIS
        The text of the declared version's exported schema, derived from the previous one.
    .PARAMETER Database
        One row from Get-RoomDatabaseRegistry (scripts/quality/lib/room-databases.ps1, dot-sourced by
        the caller).
    .PARAMETER RepoRoot
        Repository root the row was resolved against.
    #>
    param(
        [Parameter(Mandatory)][object]$Database,
        [Parameter(Mandatory)][string]$RepoRoot
    )

    $catalog = Join-Path $RepoRoot 'gradle/libs.versions.toml'
    if (-not (Test-FmsFileDoPath -LiteralPath $catalog)) { Stop-RoomSchema 2 'gradle/libs.versions.toml is missing, so the Room version cannot be read' }
    $room = [regex]::Match((Get-FmsFileDoContent -LiteralPath $catalog -Raw), '(?m)^androidx-room-compiler\s*=\s*"(?<v>[^"]+)"')
    if (-not $room.Success -or -not $room.Groups['v'].Value.StartsWith($Script:RoomSchemaProvenLine)) {
        Stop-RoomSchema 2 "room-compiler '$($room.Groups['v'].Value)' is outside the proven $($Script:RoomSchemaProvenLine)x line - re-prove the identity hash first"
    }

    $source = Read-RoomDatabaseSource $Database $RepoRoot
    $version = $source.Version
    $basePath = Join-Path $Database.SchemaDir "$($version - 1).json"
    if (-not (Test-FmsFileDoPath -LiteralPath $basePath)) { Stop-RoomSchema 2 "the previous schema $($version - 1).json is missing" }
    $baseText = Get-FmsFileDoContent -LiteralPath $basePath -Raw
    $baseHash = (ConvertFrom-RoomSchemaText $baseText).database.identityHash
    $recomputed = Get-RoomIdentityHash $baseText
    if ($recomputed -cne $baseHash) { Stop-RoomSchema 2 "the hash algorithm does not reproduce $($version - 1).json - expected: $baseHash | actual: $recomputed" }

    $hops = @(Get-RoomMigrationSource -Database $Database | Where-Object { $_.From -eq ($version - 1) -and $_.To -eq $version })
    if ($hops.Count -ne 1) { Stop-RoomSchema 2 "expected exactly one migration $($version - 1) -> $version, found $($hops.Count)" }
    $changes = @(Get-RoomMigrationChange $hops[0].Text)

    $schema = ConvertFrom-RoomSchemaText $baseText
    $tables = [System.Collections.Generic.List[object]]::new([object[]]@($schema.database.entities))
    # Columns go first and in declaration order, so each finds its predecessor already seated.
    $ordered = @(foreach ($entity in $source.Entities) {
            foreach ($property in $entity.Properties) {
                $changes | Where-Object { $_.Kind -eq 'column' -and $_.Table -ceq $entity.TableName -and $_.Name -ceq $property.Column }
            }
        })
    $ordered += @($changes | Where-Object { $_.Kind -eq 'column' -and $_ -notin $ordered })
    $ordered += @($changes | Where-Object { $_.Kind -eq 'index' })
    foreach ($change in $ordered) {
        $at = -1
        for ($i = 0; $i -lt $tables.Count; $i++) { if ($tables[$i].tableName -ceq $change.Table) { $at = $i } }
        $entity = $source.Entities | Where-Object { $_.TableName -ceq $change.Table } | Select-Object -First 1
        if ($at -lt 0 -or $null -eq $entity) { Stop-RoomSchema 1 "the migration changes table $($change.Table), which the previous schema or the entity list lacks" }
        if ($change.Kind -eq 'column') { Add-RoomColumn $tables[$at] $entity $change }
        else { $tables[$at] = Add-RoomIndex $tables[$at] $entity $change }
    }
    $schema.database.entities = $tables.ToArray()
    $schema.database.version = $version

    $gaps = @(Get-RoomCoverageGap $schema $source.Entities)
    if ($gaps.Count -gt 0) { Stop-RoomSchema 1 ("the entities and the derived schema disagree:`n  " + ($gaps -join "`n  ")) }

    $hash = Get-RoomIdentityHash ($schema | ConvertTo-Json -Depth 30)
    $schema.database.identityHash = $hash
    $schema.database.setupQueries = @($schema.database.setupQueries | ForEach-Object { $_.Replace($baseHash, $hash) })

    # ConvertTo-Json reproduces Room's two-space layout byte for byte; only the newline needs fixing.
    $text = ($schema | ConvertTo-Json -Depth 30) -replace "`r`n", "`n"
    return [pscustomobject]@{ Version = $version; Text = $text; IdentityHash = $hash; Changes = $changes }
}
