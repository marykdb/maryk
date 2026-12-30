package maryk.service

@Deprecated("Use maryk.refs.View", ReplaceWith("View", "maryk.refs.View"))
fun interface View<in T, out R> {
    fun project(value: T): R
}
