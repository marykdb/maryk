package maryk.core.properties.definitions.index

import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.models.RootDataModel
import maryk.core.models.migration.MigrationStatus.NewIndicesOnExistingProperties
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.index.SplitOn.WordBoundary
import maryk.core.properties.definitions.index.SplitOn.Whitespace
import maryk.core.properties.definitions.set
import maryk.core.properties.definitions.string
import maryk.core.query.DefinitionsConversionContext
import maryk.core.yaml.MarykYamlReader
import maryk.test.ByteCollector
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.expect

internal class NormalizeTest {
    object MarykModel : RootDataModel<MarykModel>(
        indexes = { listOf(Normalize(MarykModel.value.ref())) },
    ) {
        val value by string(
            index = 1u,
            final = true
        )
    }

    object TokenModel : RootDataModel<TokenModel>(
        indexes = {
            listOf(
                AnyOf(
                    "name",
                    TokenModel.family.ref().normalize().split(Whitespace),
                    TokenModel.ref { given.any() }.normalize().split(Whitespace),
                )
            )
        }
    ) {
        val family by string(index = 1u, final = true)
        val given by set(
            index = 2u,
            required = false,
            final = true,
            valueDefinition = StringDefinition()
        )
    }

    object LegacyNormalizeModel : RootDataModel<LegacyNormalizeModel>(
        name = "NormalizeUpgradeModel",
        indexes = { listOf(LegacyNormalize(LegacyNormalizeModel.value.ref())) },
    ) {
        val value by string(index = 1u, final = true)
    }

    object CurrentNormalizeModel : RootDataModel<CurrentNormalizeModel>(
        name = "NormalizeUpgradeModel",
        indexes = { listOf(Normalize(CurrentNormalizeModel.value.ref())) },
    ) {
        val value by string(index = 1u, final = true)
    }

    @Test
    fun testNormalizeEncoding() {
        with(MarykModel.Meta.indexes!![0] as Normalize) {
            val bc = ByteCollector()
            bc.reserve(15)
            writeStorageBytes(" José  García-López ", bc::write)
            expect("josegarcialopez") { readStorageBytes(bc.size, bc::read) }
            expect("6a6f73656761726369616c6f70657a") { bc.bytes!!.toHexString() }
        }
    }

    @Test
    fun testNormalizeDiverseStrings() {
        expect("oconnor") { normalizeStringForIndex("O’Connor") }
        expect("aegir") { normalizeStringForIndex("Ægir") }
        expect("emilezola") { normalizeStringForIndex("Émile Zola") }
        expect("elodie") { normalizeStringForIndex("e\u0301lodie") }
        expect("vanderwaals") { normalizeStringForIndex("van   der - Waals") }
        expect("strasse") { normalizeStringForIndex("Straße") }
        expect("dangelo") { normalizeStringForIndex("D’Angelo") }
        expect("jose") { normalizeStringForIndex("José") }
        expect("angstrom") { normalizeStringForIndex("Ångström") }
        expect("sorina") { normalizeStringForIndex("Șorîna") }
        expect("lukasz") { normalizeStringForIndex("Łukasz") }
        expect("soren") { normalizeStringForIndex("Søren") }
        expect("francoisdupont") { normalizeStringForIndex("François Dupont") }
        expect("ocasey") { normalizeStringForIndex("O'Casey") }
        expect("thorbjorn") { normalizeStringForIndex("Þorbjörn") }
        expect("daoud") { normalizeStringForIndex("Dāoūd") }
        expect("resume") { normalizeStringForIndex("Résumé") }
        expect("zoe") { normalizeStringForIndex("Zoë") }
        expect("nunez") { normalizeStringForIndex("Núñez") }
        expect("smorrebrod") { normalizeStringForIndex("Smørrebrød") }
    }

    @Test
    fun keepsCanonicalAsciiAndMapsPunctuationAndCaseAcrossTheFullAlphabet() {
        val ascii = (0..127).map(Int::toChar).joinToString("")
        val controls = (0..31).map(Int::toChar).joinToString("")
        val letters = "abcdefghijklmnopqrstuvwxyz"
        assertEquals(controls + "0123456789" + letters + letters + '\u007f', normalizeStringForIndex(ascii))
        assertEquals("record1234", normalizeStringForIndex("record1234"))
        assertEquals("record1234suffix", normalizeStringForIndex("record1234 Suffix"))
        assertEquals("record1234emile", normalizeStringForIndex("record1234 Émile"))
    }

    @Test
    fun usesPinnedUnicodeDataForCasingAndCharacterCategories() {
        assertEquals("\u0264", normalizeStringForIndex("\uA7CB"))
        assertEquals("ας", normalizeStringForIndex("ΑΣ"))
        assertEquals("ασα", normalizeStringForIndex("ΑΣ’Α"))
        assertEquals("i", normalizeStringForIndex("İ"))
        assertEquals("ab", normalizeStringForIndex("A😀B"))
        assertEquals("\ud801\udc28", normalizeStringForIndex("\ud801\udc00"))
    }

    @Test
    fun canonicallyEquivalentStringsProduceTheSameIndexBytes() {
        with(MarykModel.Meta.indexes!![0] as Normalize) {
            for (value in listOf("Ǻ", "A\u030A\u0301")) {
                val bytes = ByteCollector()
                bytes.reserve(calculateStorageByteLength(value))
                writeStorageBytes(value, bytes::write)
                assertEquals("61", bytes.bytes!!.toHexString())
            }
        }
    }

    private val context = DefinitionsConversionContext(
        propertyDefinitions = MarykModel
    )

    @Test
    fun convertDefinitionToProtoBufAndBack() {
        checkProtoBufConversion(
            value = Normalize(MarykModel.value.ref()),
            dataModel = Normalize.Model,
            context = { context }
        )
    }

    @Test
    fun convertDefinitionToJSONAndBack() {
        checkJsonConversion(
            value = Normalize(MarykModel.value.ref()),
            dataModel = Normalize.Model,
            context = { context }
        )
    }

    @Test
    fun convertDefinitionToYAMLAndBack() {
        expect("!Ref value") {
            checkYamlConversion(
                value = Normalize(MarykModel.value.ref()),
                dataModel = Normalize.Model,
                context = { context }
            )
        }
    }

    @Test
    fun toReferenceStorageBytes() {
        expect("000e020a09") { Normalize(MarykModel.value.ref()).toReferenceStorageByteArray().toHexString() }
    }

    @Test
    fun legacyNormalizeSignatureTriggersIndexRebuild() {
        val migration = assertIs<NewIndicesOnExistingProperties>(
            CurrentNormalizeModel.isMigrationNeeded(LegacyNormalizeModel)
        )

        assertEquals(
            listOf(CurrentNormalizeModel.Meta.indexes!!.single().referenceStorageByteArray),
            migration.indexesToIndex.map { it.referenceStorageByteArray },
        )
    }

    @Test
    fun splitAndAnyOfEmitTokens() {
        val values = TokenModel.create {
            family with "van der Berg"
            given with setOf("José María")
        }

        expect(listOf("berg", "der", "jose", "maria", "van")) {
            TokenModel.Meta.indexes!![0].toStorageByteArrays(values)
                .map { it.decodeToString() }
                .sorted()
        }
    }

    @Test
    fun streamedNormalizeAndSplitEntriesEmitEveryToken() {
        val index = AnyOf(
            TokenModel.family.ref().normalize().split(Whitespace),
            TokenModel.ref { given.any() }.normalize().split(Whitespace),
        )
        val values = TokenModel.create {
            family with "van der Berg"
            given with setOf("José María")
        }
        val entries = mutableListOf<ByteArray>()

        index.forEachStorageByteArrayForIndex(values) { entries += it }

        expect(listOf("berg", "der", "jose", "maria", "van")) {
            entries.map { entry -> decodeIndexString(entry, 0, entry.size - 1) }.sorted()
        }
        assertEquals(
            index.toStorageByteArraysForIndex(values).map { it.toHexString() },
            entries.map { it.toHexString() },
        )
    }

    @Test
    fun standaloneSplitEmitsEachDistinctToken() {
        val index = TokenModel.family.ref().normalize().split(Whitespace)
        val values = TokenModel.create { family with "Alpha beta alpha" }
        val entries = index.toStorageByteArraysForIndex(values)
        assertEquals(listOf("alpha", "beta"), entries.map { decodeIndexString(it, 0, it.size - 1) })
        val streamed = buildList<ByteArray> { index.forEachStorageByteArrayForIndex(values, emit = ::add) }
        assertEquals(entries.map { it.toHexString() }, streamed.map { it.toHexString() })
        assertEquals(emptyList(), index.toStorageByteArraysForIndex(TokenModel.create { family with " " }))
    }

    @Test
    fun standaloneSplitHasASeparateDescriptorFromLegacyRows() {
        val complete = Split(MarykModel.value.ref(), Whitespace)
        val yaml = checkYamlConversion(complete, Split.Model, context = { context })
        val legacyYaml = yaml.lines().filterNot { it.trimStart().startsWith("rowFormat:") }.joinToString("\n")
        val legacy = Split.Model.Serializer.readJson(MarykYamlReader(legacyYaml), context).toDataObject()
        assertEquals(complete.on, legacy.on)
        assertEquals(complete.reference, legacy.reference)
        assertNotEquals(complete.referenceStorageByteArray, legacy.referenceStorageByteArray)
    }

    @Test
    fun anyOfCalculateStorageByteLengthForIndexUsesLongestToken() {
        val values = TokenModel.create {
            family with "ab"
            given with setOf("z", "longer token")
        }

        val lengths = TokenModel.Meta.indexes!![0].toStorageByteArraysForIndex(values).map { it.size }
        assertEquals(lengths.max(), TokenModel.Meta.indexes!![0].calculateStorageByteLengthForIndex(values))
    }

    @Test
    fun splitOnNameEmitsHyphenatedNameTokens() {
        val index = AnyOf(
            "name",
            TokenModel.family.ref(),
            TokenModel.ref { given.any() }
        ).normalize().split(WordBoundary)

        val values = TokenModel.create {
            family with "García-López"
            given with setOf("Jean-Luc")
        }

        expect(listOf("garcia", "jean", "lopez", "luc")) {
            index.toStorageByteArrays(values)
                .map { it.decodeToString() }
                .sorted()
        }
    }

    @Test
    fun namedSearchQueryTermsAreDedupedByContent() {
        val index = AnyOf(
            "name",
            TokenModel.family.ref(),
            TokenModel.ref { given.any() }
        ).normalize().split(WordBoundary)

        expect(listOf("garcia")) {
            index.queryToStorageByteArrays("garcia")
                .map { decodeIndexString(it, 0, it.size) }
        }
    }

    @Test
    fun anyOfKeepsNameAcrossTransforms() {
        val index = AnyOf(
            "name",
            TokenModel.family.ref(),
            TokenModel.ref { given.any() }
        ).normalize().split(Whitespace)

        expect("name") { index.name }
    }

    @Test
    fun namedAnyOfIndexesShouldBeUnique() {
        assertFailsWith<IllegalArgumentException> {
            object : RootDataModel<RootDataModel<*>>(
                indexes = {
                    listOf(
                        AnyOf("name", MarykModel.value.ref()),
                        AnyOf("name", MarykModel.value.ref())
                    )
                },
                name = "DuplicateNameModel"
            ) {}.Meta
        }
    }
}
