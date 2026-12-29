# Run-Tests.ps1 (S2341) - regression suite for the Gson persistence contract gate's type parsing.
#
# The gate read a declared type with the character class [^=,)]+, which cannot tell a comma separating
# type arguments from a comma separating declarations. `Map<String, WearStreamUsage>` was therefore read
# as `Map<String`, and that truncation failed in two opposite directions:
#
#   - at a serialization point it named no model, so a fully pinned model was reported as a point with an
#     unresolvable type - a loud false red;
#   - at a durable model's property it dropped the value model from the transitive walk, so an unpinned
#     model behind `Map<K, Model>` was never judged at all - a silent false green, which is the exact
#     failure the gate exists to prevent.
#
# Neither shape exists in the repository right now: S2146 worked its `Map<String, WearStreamUsage>` around
# by storing a list instead, so a run against the real tree proves nothing either way. Every case here
# therefore runs against a synthetic repository built under temp/scratch and removed in a finally block,
# handed to the gate through -RepoRoot. Nothing here writes into app_v2/src or wear/src.
#
# Usage:  pwsh -NoProfile -File scripts/quality/assert-gson-persistence-contract.tests/Run-Tests.ps1
#
# Exit codes:
#   0   all cases pass.
#   1   at least one case failed.

[CmdletBinding()]
param()

$fmsGuard = "$PSScriptRoot/../../utils/filedo-guard.ps1"
if ([IO.File]::Exists($fmsGuard)) { . $fmsGuard } else { Set-Alias -Name Test-FmsFileDoPath -Value Test-Path; Set-Alias -Name Set-FmsFileDoContent -Value Set-Content; Set-Alias -Name New-FmsFileDoItem -Value New-Item }

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot '..\..\utils\filedo-cli.ps1')

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..' '..' '..')).Path
$gateScript = Join-Path $repoRoot 'scripts/quality/assert-gson-persistence-contract.ps1'
$pwshExe = if (Test-FmsFileDoPath "$env:ProgramFiles\PowerShell\7\pwsh.exe") {
    "$env:ProgramFiles\PowerShell\7\pwsh.exe"
}
else { 'pwsh' }

$script:pass = 0
$script:fail = 0
$script:roots = [System.Collections.Generic.List[string]]::new()

function Assert-That([string]$name, [bool]$ok, [string]$detail) {
    if ($ok) {
        Write-Host "  PASS  $name" -ForegroundColor Green
        $script:pass++
    }
    else {
        Write-Host "  FAIL  $name -> $detail" -ForegroundColor Red
        $script:fail++
    }
}

# The package is unique to this suite so no fixture name can collide with a key in the real exemption
# registry, which the gate reads from beside itself rather than from the root under test.
function New-Fixture {
    param([string]$Suffix, [string]$Source, [hashtable]$Sources, [string]$Proguard)

    $root = Join-Path $repoRoot "temp/scratch/gson-contract-fixture-$PID-$Suffix"
    $files = [ordered]@{}
    if ($Source) { $files['Fixture.kt'] = $Source }
    if ($Sources) {
        foreach ($name in $Sources.Keys) { $files[$name] = $Sources[$name] }
    }
    foreach ($name in $files.Keys) {
        $text = $files[$name]
        # The gate reads a package from the file rather than from the path, but a fixture written where its
        # package says it lives stays readable when a failing case leaves its root behind.
        $package = ([regex]::Match($text, '(?m)^package\s+([\w.]+)')).Groups[1].Value
        $packageDir = Join-Path $root ('app_v2/src/main/java/' + ($package -replace '\.', '/'))
        New-FmsFileDoItem -ItemType Directory -Path $packageDir -Force | Out-Null
        Set-FmsFileDoContent -Path (Join-Path $packageDir $name) -Value $text -Encoding utf8
    }
    # A keep rule is the second form of pinning the gate accepts, so a case about keep-rule matching needs
    # the fixture root to carry its own rules file - the gate reads the module's, never the repository's.
    if ($Proguard) {
        $modulePath = Join-Path $root 'app_v2'
        New-FmsFileDoItem -ItemType Directory -Path $modulePath -Force | Out-Null
        Set-FmsFileDoContent -Path (Join-Path $modulePath 'proguard-rules.pro') -Value $Proguard -Encoding utf8
    }
    $script:roots.Add($root)
    return $root
}

function Invoke-Gate {
    param([string]$Root)

    # -Module app_v2 rather than the default 'all': a single-module run skips the stale-exemption pass,
    # which against a fixture root would legitimately declare every real registry entry unused.
    $output = & $pwshExe -NoProfile -File $gateScript -Module app_v2 -Gate -RepoRoot $Root 2>&1
    return [pscustomobject]@{
        code = $LASTEXITCODE
        text = ($output | ForEach-Object { $_.ToString() }) -join "`n"
    }
}

# A durable sink has to be identifiable in every fixture, otherwise the point is durable for the wrong
# reason ('unidentified') and the case would still pass after the parser regressed.
$pinnedMap = @'
package com.fixture.s2341

import android.content.Context
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName

data class PinnedUsage(
    @SerializedName("identity") val identity: String,
    @SerializedName("count") val count: Int
)

class PinnedMapStore(private val gson: Gson, private val context: Context) {
    fun store(updated: Map<String, PinnedUsage>) {
        val prefs = context.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        prefs.edit().putString("usage", gson.toJson(updated)).apply()
    }
}
'@

$unpinnedMap = @'
package com.fixture.s2341

import android.content.Context
import com.google.gson.Gson

data class BareUsage(
    val identity: String,
    val count: Int
)

class BareMapStore(private val gson: Gson, private val context: Context) {
    fun store(updated: Map<String, BareUsage>) {
        val prefs = context.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        prefs.edit().putString("usage", gson.toJson(updated)).apply()
    }
}
'@

$mapProperty = @'
package com.fixture.s2341

import android.content.Context
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName

data class Envelope(
    @SerializedName("id") val id: String,
    @SerializedName("byKey") val byKey: Map<String, Detail>
)

data class Detail(
    val label: String,
    val weight: Int
)

class EnvelopeStore(private val gson: Gson, private val context: Context) {
    fun store(envelope: Envelope) {
        val prefs = context.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        prefs.edit().putString("envelope", gson.toJson(envelope)).apply()
    }
}
'@

$nestedMap = @'
package com.fixture.s2341

import android.content.Context
import com.google.gson.Gson

data class NestedItem(
    val label: String
)

class NestedStore(private val gson: Gson, private val context: Context) {
    fun store(grouped: Map<String, List<NestedItem>>) {
        val prefs = context.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        prefs.edit().putString("grouped", gson.toJson(grouped)).apply()
    }
}
'@

$singleArgument = @'
package com.fixture.s2341

import android.content.Context
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName

data class SimpleRecord(
    @SerializedName("identity") val identity: String
)

class SimpleListStore(private val gson: Gson, private val context: Context) {
    fun store(records: List<SimpleRecord>) {
        val prefs = context.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        prefs.edit().putString("records", gson.toJson(records)).apply()
    }
}
'@

$nestedKeepRule = @'
package com.fixture.s2653

import android.content.Context
import com.google.gson.Gson

data class OuterPayload(
    val nested: Nested? = null
) {
    data class Nested(
        val label: String,
        val weight: Int
    )
}

class OuterStore(private val gson: Gson, private val context: Context) {
    fun store(payload: OuterPayload) {
        val prefs = context.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        prefs.edit().putString("payload", gson.toJson(payload)).apply()
    }
}
'@

$nestedKeepRuleProguard = @'
-keepclassmembers class com.fixture.s2653.Outer** { <fields>; }
'@

# Two files in one package, and the pinned declaration sorts first so it is the one a first-wins index
# answers with - without that ordering the case passes against the defect it exists to catch.
$collisionEvent = @'
package com.fixture.s2653

import android.content.Context
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName

sealed interface Event {
    data class Capture(
        @SerializedName("kind") val kind: String
    ) : Event
}

class EventStore(private val gson: Gson, private val context: Context) {
    fun store(capture: Event.Capture) {
        val prefs = context.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        prefs.edit().putString("event", gson.toJson(capture)).apply()
    }
}
'@

$collisionSerialized = @'
package com.fixture.s2653

import android.content.Context
import com.google.gson.Gson

data class Capture(
    val destination: String,
    val enabled: Boolean
)

class CaptureStore(private val gson: Gson, private val context: Context) {
    fun store(capture: Capture) {
        val prefs = context.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        prefs.edit().putString("capture", gson.toJson(capture)).apply()
    }
}
'@

$gsonTreeType = @'
package com.fixture.s2840

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonObject

class StampReader(private val gson: Gson, private val context: Context) {
    fun read(): String {
        val prefs = context.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        val tree = gson.fromJson(prefs.getString("payload", "") ?: "", JsonObject::class.java)
        return tree.get("kind").asString
    }
}
'@

# The project declares its own Instant, unannotated, so a walk that resolves the imported simple name into
# it fails the run - which is exactly what the case has to be able to observe. It sits in its own file
# because that is the real shape: a declaration inside the serializing file is what the reference means
# whatever the imports say, and that preference (S2653) is deliberately left ahead of this one.
$importedCollision = @'
package com.fixture.s2840

data class Instant(
    val ticks: Long
)
'@

$importedSimpleName = @'
package com.fixture.s2840

import android.content.Context
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import java.time.Instant

data class Account(
    @SerializedName("identity") val identity: String,
    @SerializedName("boundAt") val boundAt: Instant
)

class AccountStore(private val gson: Gson, private val context: Context) {
    fun store(account: Account) {
        val prefs = context.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        prefs.edit().putString("account", gson.toJson(account)).apply()
    }
}
'@

# The identifier is first mentioned by a conditional assignment and only typed by the parameter of the
# function that serializes it, which is the shape the walk used to read as a constructor call.
$conditionalAssignment = @'
package com.fixture.s2840

import android.content.Context
import com.google.gson.Gson

data class FixtureAck(
    val requestId: String
)

class AckStore(private val gson: Gson, private val context: Context) {
    fun handle(incoming: String?) {
        val ack = if (incoming == null) {
            FixtureAck(requestId = "")
        } else {
            FixtureAck(requestId = incoming)
        }
        answer(ack)
    }

    private fun answer(ack: FixtureAck) {
        val prefs = context.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        prefs.edit().putString("ack", gson.toJson(ack)).apply()
    }
}
'@

$parameterizedToken = @'
package com.fixture.s3068

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

data class Tombstone(
    val identity: String,
    val removedAt: Long
)

class TombstoneStore(private val gson: Gson, private val context: Context) {
    fun read(): List<Tombstone> {
        val prefs = context.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        val stored = prefs.getString("tombstones", null) ?: return emptyList()
        return gson.fromJson(stored, TOMBSTONE_LIST_TYPE) ?: emptyList()
    }

    private companion object {
        val TOMBSTONE_LIST_TYPE =
            TypeToken.getParameterized(List::class.java, Tombstone::class.java).type
    }
}
'@

try {
    Write-Host 'assert-gson-persistence-contract.tests' -ForegroundColor Cyan

    # S3068: app_v2 moved every Gson type off the anonymous `TypeToken<List<Foo>>()` subclass, whose
    # generic superclass R8 strips - it crashed the shipped build in a class initializer. The resolver
    # read only the anonymous form, so each converted call site turned into a point with an unresolvable
    # type and the gate went red over the fix. The declaration wraps onto a second line here on purpose:
    # that is the shape the converted sources take, being past 120 characters on one line, and a resolver
    # reading a single line finds nothing but `val TOMBSTONE_LIST_TYPE =`. Unpinned on purpose, so the
    # case observes the model being REACHED - a pinned model passes whether the walk arrived or not.
    $result = Invoke-Gate -Root (New-Fixture -Suffix 'parameterized-token' -Source $parameterizedToken)
    Assert-That 'a wrapped TypeToken.getParameterized declaration is not an unresolvable type' `
    ($result.text -notmatch 'unresolved-type') "gate reported an unresolvable type: $($result.text)"
    Assert-That 'the model behind getParameterized is judged as the model, not as a parse failure' `
    ($result.text -match 'annotated-none\s+com\.fixture\.s3068\.Tombstone') "expected an annotated-none line for Tombstone: $($result.text)"

    # The case the ticket was opened on. Before the fix this exited 1 with an unresolvable-type line
    # pointing at a model whose every field carried @SerializedName.
    $result = Invoke-Gate -Root (New-Fixture -Suffix 'pinned-map' -Source $pinnedMap)
    Assert-That 'two-argument generic at a serialization point resolves to its value model' `
    ($result.code -eq 0) "expected exit 0, got $($result.code): $($result.text)"
    Assert-That 'a pinned model behind Map<K, V> is not reported as an unresolvable type' `
    ($result.text -notmatch 'unresolved-type') "gate still reported an unresolvable type: $($result.text)"

    # The same shape with the model unpinned has to be reported as the model's own violation, not as a
    # point the gate could not read: those two findings ask the reader for opposite actions.
    $result = Invoke-Gate -Root (New-Fixture -Suffix 'unpinned-map' -Source $unpinnedMap)
    Assert-That 'an unpinned model behind Map<K, V> fails the gate' `
    ($result.code -eq 1) "expected exit 1, got $($result.code): $($result.text)"
    Assert-That 'the unpinned model is named as unannotated, not as an unresolvable type' `
    ($result.text -match 'annotated-none\s+com\.fixture\.s2341\.BareUsage') "expected an annotated-none line for BareUsage: $($result.text)"

    # The silent half. Envelope itself is fully pinned, so before the fix the run was green and Detail was
    # never judged at all - no output line anywhere said a model had been skipped.
    $result = Invoke-Gate -Root (New-Fixture -Suffix 'map-property' -Source $mapProperty)
    Assert-That 'a Map<K, Model> property carries the walk into its value model' `
    ($result.code -eq 1) "expected exit 1, got $($result.code): $($result.text)"
    Assert-That 'the value model reached only through a Map property is named' `
    ($result.text -match 'annotated-none\s+com\.fixture\.s2341\.Detail') "expected an annotated-none line for Detail: $($result.text)"

    # Nesting is handled without recursing into element types: Get-TypeName lifts every identifier out of
    # whatever the parser returns, so depth costs the parser nothing.
    $result = Invoke-Gate -Root (New-Fixture -Suffix 'nested-map' -Source $nestedMap)
    Assert-That 'Map<String, List<Model>> resolves to the innermost model' `
    ($result.text -match 'annotated-none\s+com\.fixture\.s2341\.NestedItem') "expected an annotated-none line for NestedItem: $($result.text)"

    # The control: the single-argument form always worked, and has to keep working. Without it a parser
    # that returned nothing at all would still pass three of the four cases above.
    $result = Invoke-Gate -Root (New-Fixture -Suffix 'single-argument' -Source $singleArgument)
    Assert-That 'the single-argument generic still resolves and stays green' `
    ($result.code -eq 0) "expected exit 0, got $($result.code): $($result.text)"

    # S2653, the loud half: R8 spells a nested class Outer$Inner and matches a keep rule against that
    # spelling. While the index flattened it to package.Inner, the rule that really covered the eight
    # backup settings groups matched nothing and the gate reported a debt the tree did not carry.
    $result = Invoke-Gate -Root (New-Fixture -Suffix 'nested-keep-rule' -Source $nestedKeepRule -Proguard $nestedKeepRuleProguard)
    Assert-That 'a nested model kept by a rule on its outer name passes' `
    ($result.code -eq 0) "expected exit 0, got $($result.code): $($result.text)"
    Assert-That 'the nested model is not reported as unannotated' `
    ($result.text -notmatch 'annotated-none') "expected no annotated-none line: $($result.text)"

    # S2653, the silent half: one module declaring the same simple name twice made the serialized model
    # inherit the other one's properties and verdict, so an unpinned model read as green.
    $result = Invoke-Gate -Root (New-Fixture -Suffix 'name-collision' -Sources @{
            'Events.kt'     = $collisionEvent
            'Serialized.kt' = $collisionSerialized
        })
    Assert-That 'a same-named model in another file does not answer for the serialized one' `
    ($result.code -eq 1) "expected exit 1, got $($result.code): $($result.text)"
    Assert-That 'the unpinned model in the serializing file is the one named' `
    ($result.text -match 'annotated-none\s+com\.fixture\.s2653\.Capture\b') "expected an annotated-none line for the serialized Capture: $($result.text)"

    # S2840: Gson's own tree types carry no project field and no project name, so a point reading one has
    # nothing to pin. Reporting it as unresolvable asked the registry for an entry excusing a pin that could
    # not exist.
    $result = Invoke-Gate -Root (New-Fixture -Suffix 'gson-tree-type' -Source $gsonTreeType)
    Assert-That 'a point reading JsonObject is not reported as an unresolvable type' `
    ($result.text -notmatch 'unresolved-type') "gate reported an unresolvable type: $($result.text)"
    Assert-That 'a point reading a Gson tree type keeps the run green' `
    ($result.code -eq 0) "expected exit 0, got $($result.code): $($result.text)"

    # S2840: the property names java.time.Instant, which the file imports. Resolving the simple name into
    # the project's own Instant judged a model that reaches no sink and failed the run on its fields.
    $result = Invoke-Gate -Root (New-Fixture -Suffix 'imported-simple-name' -Sources @{
            'Account.kt' = $importedSimpleName
            'Instant.kt' = $importedCollision
        })
    Assert-That 'a property typed by an imported class is not resolved into a same-named project model' `
    ($result.text -notmatch 'com\.fixture\.s2840\.Instant') "the imported name was judged as a project model: $($result.text)"
    Assert-That 'the run stays green when every serialized model is pinned' `
    ($result.code -eq 0) "expected exit 0, got $($result.code): $($result.text)"

    # S2840: `val ack = if (..)` was read as the construction of a type called `if`, and since the walk
    # returns at the first line mentioning the name, the parameter that really types it was never reached.
    $result = Invoke-Gate -Root (New-Fixture -Suffix 'conditional-assignment' -Source $conditionalAssignment)
    Assert-That 'a conditionally assigned identifier resolves to the parameter type that serializes it' `
    ($result.text -notmatch 'unresolved-type') "gate reported an unresolvable type: $($result.text)"
    Assert-That 'the model behind that identifier is judged, and its missing annotations reported' `
    ($result.text -match 'annotated-none\s+com\.fixture\.s2840\.FixtureAck') "expected an annotated-none line for FixtureAck: $($result.text)"

    # S4297: a property with its own getter and no initializer has no backing field, so Gson never
    # serializes it. Three broadcast DTOs carried such getters and the gate read them as unpinned fields.
    $computedGetters = @'
package com.fixture.s4297

import android.content.Context
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName

data class ComputedFlags(
    @SerializedName("scheme") val scheme: String
) {
    val isKnown: Boolean get() = scheme == "known"
    val isLong: Boolean
        get() = scheme.length > 4
}

class ComputedFlagsStore(private val gson: Gson, private val context: Context) {
    fun store(flags: ComputedFlags) {
        val prefs = context.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        prefs.edit().putString("flags", gson.toJson(flags)).apply()
    }
}
'@
    $result = Invoke-Gate -Root (New-Fixture -Suffix 'computed-getters' -Source $computedGetters)
    Assert-That 'a getter-only property, one-line or two-line, is not reported as unannotated' `
    ($result.code -eq 0) "expected exit 0, got $($result.code): $($result.text)"

    # S4297, the other side: an initialised property is still a serialized field and still needs its pin,
    # even with a getter-only property declared beside it.
    $backedBesideGetter = @'
package com.fixture.s4297

import android.content.Context
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName

data class BackedFlags(
    @SerializedName("scheme") val scheme: String
) {
    val tally: Int = 0
    val label: String
        get() = scheme
}

class BackedFlagsStore(private val gson: Gson, private val context: Context) {
    fun store(flags: BackedFlags) {
        val prefs = context.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        prefs.edit().putString("flags", gson.toJson(flags)).apply()
    }
}
'@
    $result = Invoke-Gate -Root (New-Fixture -Suffix 'backed-beside-getter' -Source $backedBesideGetter)
    Assert-That 'an initialised property beside a getter-only one is still reported as unannotated' `
    ($result.code -eq 1 -and $result.text -match 'unannotated:\s*tally') "expected exit 1 naming tally, got $($result.code): $($result.text)"
    Assert-That 'the getter-only property is not named among the unannotated fields' `
    ($result.text -notmatch 'unannotated:[^\r\n]*\blabel\b') "getter-only label was reported: $($result.text)"

    # Release 51 sweep: `toJson(change(entries))` invokes a lambda parameter in place. The declaration index
    # ignores case, so the constructor-form branch read `change(` as a construction of the module's enum
    # `Change`, reported that enum's constants as persisted, and never judged the model the lambda returns.
    $lambdaInvoke = @'
package com.fixture.s0484

import android.content.Context
import com.google.gson.Gson

enum class Change {
    INSTALLED,
    REMOVED,
}

data class JournalEntry(
    val uri: String
)

class Journal(private val gson: Gson, private val context: Context) {
    private fun mutate(change: (List<JournalEntry>) -> List<JournalEntry>) {
        val prefs = context.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        prefs.edit().putString("entries", gson.toJson(change(emptyList()))).apply()
    }
}
'@
    $result = Invoke-Gate -Root (New-Fixture -Suffix 'lambda-invoke' -Source $lambdaInvoke)
    Assert-That 'a lowercase lambda invoked inside toJson is not read as a same-named enum' `
    ($result.text -notmatch 'com\.fixture\.s0484\.Change') "the enum was reported as persisted: $($result.text)"
    Assert-That 'the model the lambda returns is judged and its missing annotations reported' `
    ($result.text -match 'annotated-none\s+com\.fixture\.s0484\.JournalEntry') "expected an annotated-none line for JournalEntry: $($result.text)"

    # FMSAND-5706: companion object members and `by lazy` properties are never serialized by Gson.
    $companionAndLazy = @'
package com.fixture.fmsand5706

import android.content.Context
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName

data class RecordWithNonFields(
    @SerializedName("id") val id: String
) {
    val cachedUpper: String by lazy { id.uppercase() }
    val wrappedLazy: Int
        by lazy(LazyThreadSafetyMode.NONE) { id.length }

    companion object {
        const val SCHEMA_VERSION: Int = 1
        val DEFAULT_ID: String = "none"
    }
}

class RecordStore(private val gson: Gson, private val context: Context) {
    fun store(record: RecordWithNonFields) {
        val prefs = context.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        prefs.edit().putString("record", gson.toJson(record)).apply()
    }
}
'@
    $result = Invoke-Gate -Root (New-Fixture -Suffix 'companion-and-lazy' -Source $companionAndLazy)
    Assert-That 'companion object members and by lazy properties do not fail a pinned model' `
    ($result.code -eq 0) "expected exit 0, got $($result.code): $($result.text)"

    $backedBesideNonFields = @'
package com.fixture.fmsand5706

import android.content.Context
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName

data class PartialWithNonFields(
    @SerializedName("id") val id: String,
    val unpinnedField: Int
) {
    val derived: String by lazy { "$id:$unpinnedField" }

    companion object {
        val TAG: String = "PartialWithNonFields"
    }
}

class PartialStore(private val gson: Gson, private val context: Context) {
    fun store(record: PartialWithNonFields) {
        val prefs = context.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        prefs.edit().putString("partial", gson.toJson(record)).apply()
    }
}
'@
    $result = Invoke-Gate -Root (New-Fixture -Suffix 'backed-beside-non-fields' -Source $backedBesideNonFields)
    Assert-That 'an unannotated backed property beside companion and by lazy still fails' `
    ($result.code -eq 1 -and $result.text -match 'unannotated:\s*unpinnedField') "expected exit 1 naming unpinnedField, got $($result.code): $($result.text)"
    Assert-That 'companion and by lazy members are not named among unannotated fields' `
    ($result.text -notmatch 'unannotated:[^\r\n]*\b(derived|TAG)\b') "non-serialized member was reported: $($result.text)"

    Write-Host ''
    Write-Host "assert-gson-persistence-contract.tests: $(if ($script:fail -gt 0) { 'FAIL' } else { 'PASS' }) (run=$($script:pass + $script:fail) skipped=0)"
}
finally {
    Remove-FmsFileDoItem -Path $script:roots -Permanent -IgnoreErrors
}

if ($script:fail -gt 0) { exit 1 }
exit 0
