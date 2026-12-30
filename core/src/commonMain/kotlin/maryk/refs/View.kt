package maryk.refs

import maryk.service.View as LegacyView

/** Projects an input into the result exposed by a typed selection. */
@Suppress("DEPRECATION")
fun interface View<in T, out R> : LegacyView<T, R> {
    override fun project(value: T): R
}
