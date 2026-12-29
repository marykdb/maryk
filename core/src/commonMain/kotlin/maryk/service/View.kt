package maryk.service

fun interface View<in T, out R> {
    fun project(value: T): R
}
