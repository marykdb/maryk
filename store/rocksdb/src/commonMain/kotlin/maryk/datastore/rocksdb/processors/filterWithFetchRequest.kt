package maryk.datastore.rocksdb.processors

import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.matchesNamedSearchIndex
import maryk.core.properties.definitions.index.matchesNamedSearchIndexPrefix
import maryk.core.properties.definitions.index.matchesNamedSearchIndexRegex
import maryk.core.properties.definitions.index.stringIndexTransform
import maryk.core.query.filters.matchesFilterWithPresence
import maryk.core.query.requests.IsFetchRequest
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.processors.helpers.HistoricalTableReader
import maryk.datastore.rocksdb.processors.helpers.RequestKeySoftDeleteCache
import maryk.datastore.rocksdb.processors.helpers.matchQualifierPresence
import maryk.datastore.rocksdb.processors.helpers.matchQualifier
import maryk.rocksdb.ReadOptions

/**
 * Test if record at [key] should be filtered based on given FetchRequest
 * Filters on soft deleted state and given filters.
 * Return true if record should be filtered away.
 */
internal fun <DM : IsRootDataModel> IsFetchRequest<DM, *>.shouldBeFiltered(
    dbAccessor: DBAccessor,
    columnFamilies: TableColumnFamilies,
    readOptions: ReadOptions,
    key: ByteArray,
    keyOffset: Int,
    keyLength: Int,
    createdVersion: ULong?, // Can be null in cases when creationVersion is certainly lower than toVersion
    toVersion: ULong?,
    normalizingIndex: IsIndexable? = null,
    checkSoftDelete: Boolean = true,
    historicalReader: HistoricalTableReader? = null,
    softDeleteCache: RequestKeySoftDeleteCache? = null,
    predicateValue: IndexPredicateValue? = null,
) = when {
    toVersion != null && createdVersion != null && createdVersion > toVersion -> true
    checkSoftDelete && this.filterSoftDeleted &&
        (softDeleteCache?.get(key, keyOffset, keyLength, createdVersion)
            ?: isSoftDeleted(dbAccessor, columnFamilies, readOptions, toVersion, key, keyOffset, keyLength, historicalReader, createdVersion)) -> true
    else -> where != null && !matchesFilterWithPresence(
        where,
        valueMatcher = { propertyReference, valueMatcher ->
            (if (toVersion == null) predicateValue?.matchString(
                this.dataModel, dbAccessor, columnFamilies, readOptions, key, keyOffset, keyLength, propertyReference, valueMatcher,
            ) else null)
                ?: dbAccessor.matchQualifier(columnFamilies, readOptions, key, keyOffset, keyLength, propertyReference, toVersion, historicalReader, valueMatcher)
        },
        presenceMatcher = { propertyReference ->
            dbAccessor.matchQualifierPresence(columnFamilies, readOptions, key.copyOfRange(keyOffset, keyOffset + keyLength), propertyReference, toVersion, historicalReader)
        },
        normalizer = { propertyReference, value ->
            val transform = normalizingIndex?.stringIndexTransform(propertyReference) ?: return@matchesFilterWithPresence value
            when (value) {
                is String -> transform.apply(value)
                else -> value
            }
        },
        searchMatcher = { name, value ->
            this.dataModel.matchesNamedSearchIndex(name, value) { propertyReference, valueMatcher ->
                dbAccessor.matchQualifier(columnFamilies, readOptions, key, keyOffset, keyLength, propertyReference, toVersion, historicalReader, valueMatcher)
            }
        },
        searchPrefixMatcher = { name, value ->
            this.dataModel.matchesNamedSearchIndexPrefix(name, value) { propertyReference, valueMatcher ->
                dbAccessor.matchQualifier(columnFamilies, readOptions, key, keyOffset, keyLength, propertyReference, toVersion, historicalReader, valueMatcher)
            }
        },
        searchRegexMatcher = { name, regex ->
            this.dataModel.matchesNamedSearchIndexRegex(name, regex) { propertyReference, valueMatcher ->
                dbAccessor.matchQualifier(columnFamilies, readOptions, key, keyOffset, keyLength, propertyReference, toVersion, historicalReader, valueMatcher)
            }
        }
    )
}
