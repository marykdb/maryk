package maryk.contract

import maryk.refs.View
import kotlinx.atomicfu.atomic
import kotlin.reflect.KProperty1
import maryk.core.models.ObjectDataModel
import maryk.*
import maryk.database.*
import maryk.service.*
import maryk.sync.*

/** A persistent collection and its explicitly public projection share one typed contract. */
class Dataset<T : Any, V : Any>(
    val source: ObjectDataModel<T, *>,
    val id: UInt,
    val path: String,
    summaryModel: ObjectDataModel<V, *>,
    val view: View<T, V>,
    val validate: (T) -> List<Issue>,
    private val transition: (T?, T) -> List<Issue>,
    storageMapping: () -> Mapping<T> = { source.mapping },
    viewMapping: () -> Mapping<V> = { summaryModel.mapping }
) {
    val type = source.transportSerializer
    val summary = summaryModel.transportSerializer
    private val storage = NativeMapping(storageMapping)
    private val projection = NativeMapping(viewMapping)
    val mapping get() = storage.get()
    val result get() = projection.get()

    fun maxLength(property: KProperty1<T, String?>) = source.maxLength(property)
    val routes = Routes(this)

    fun issues(previous: T?, proposed: T): List<Issue> = validate(proposed) + transition(previous, proposed)

    init {
        require(id > 0u && path.matches(Regex("[a-z][a-z0-9-]*")))
    }
}

/** Native properties are only registered if the caller uses a native model. */
private class NativeMapping<T : Any>(private val create: () -> Mapping<T>) {
    private val cached = atomic<Mapping<T>?>(null)
    fun get(): Mapping<T> {
        cached.value?.let { return it }
        val created = create()
        return if (cached.compareAndSet(null, created)) created else checkNotNull(cached.value)
    }
}

fun <T : Any, V : Any> ObjectDataModel<T, *>.dataset(
    id: UInt, path: String, summary: ObjectDataModel<V, *>, view: View<T, V>,
    validate: (T) -> List<Issue> = { emptyList() },
    transition: (T?, T) -> List<Issue> = { _, _ -> emptyList() }
) = Dataset(this, id, path, summary, view, validate, transition)

fun <T : Any> ObjectDataModel<T, *>.dataset(
    id: UInt, path: String, view: View<T, T> = View { it },
    validate: (T) -> List<Issue> = { emptyList() },
    transition: (T?, T) -> List<Issue> = { _, _ -> emptyList() }
) = dataset(id, path, this, view, validate, transition)

interface Repository<T : Any> {
    fun changes(after: Cursor): List<Record<T>>
    fun find(key: Key<T>): Record<T>?
    fun commit(request: Write<T>, actor: String): Outcome
}

enum class Access { Summary, History, Register }

class Service<T : Any, V : Any>(
    private val dataset: Dataset<T, V>,
    private val repository: Repository<T>,
    actor: String,
    allowed: (Access) -> Boolean
) : Endpoint<T> {
    private val policy = Policy(allowed)
    val summary = policy.operation(dataset.routes.summary.access) { key: Key<T> ->
        repository.find(key)?.let { dataset.view.project(it.value).also { view -> dataset.result.encode(view) } }
    }
    private val read = policy.operation(dataset.routes.changes.access, repository::changes)
    private val write = policy.operation(dataset.routes.submit.access) { command: Write<T> ->
        repository.commit(command, actor)
    }
    override fun submit(write: Write<T>) = this.write(write)
    override fun changes(after: Cursor) = read(after)
}
