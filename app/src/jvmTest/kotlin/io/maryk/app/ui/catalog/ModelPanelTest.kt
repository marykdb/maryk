package io.maryk.app.ui.catalog

import io.maryk.app.data.collectAggregationFields
import io.maryk.app.ui.browser.collectFilterPathInfo
import maryk.core.models.DataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.string
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private object Category : DataModel<Category>() {
    val name by string(index = 1u)
    val parent by embed(index = 2u, dataModel = { Category }, required = false)
}

private object CatalogItem : RootDataModel<CatalogItem>() {
    val title by string(index = 1u)
    val first by embed(index = 2u, dataModel = { Category })
    val second by embed(index = 3u, dataModel = { Category })
}

class ModelPanelTest {
    @Test
    fun recursionStopsOnTheCurrentPathAndLeavesBothCategoriesVisible() {
        val columns = collectPinnableColumnPaths(CatalogItem)
        assertEquals(listOf("title", "first.name", "second.name"), columns)

        val nodes = buildModelNodes(CatalogItem)
        for (category in nodes.drop(1)) {
            assertEquals(listOf("name", "parent"), category.children.map { it.label })
            assertTrue(category.children.last().children.isEmpty())
        }
    }

    @Test
    fun filtersAndAggregationsCanBrowseSharedRecursiveModels() {
        val filters = collectFilterPathInfo(CatalogItem)
        assertEquals(listOf("name", "parent"), filters.children["first"])
        assertEquals(listOf("name", "parent"), filters.children["second"])
        assertTrue(filters.paths.none { ".parent." in it })
        assertEquals(
            listOf("title", "first.name", "second.name"),
            collectAggregationFields(CatalogItem).map { it.path }
        )
    }

    @Test
    fun defaultColumnsFavorNamesWithoutFillingTheGridWithEveryMatch() {
        val columns = listOf("id", "firstName", "lastName", "project.title", "owner.name", "message")
        assertEquals(listOf("firstName", "lastName", "project.title"), defaultPinnedPaths(columns).toList())
        assertTrue(defaultPinnedPaths(listOf("tags", "message")).isEmpty())
    }
}
