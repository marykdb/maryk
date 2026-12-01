package maryk.datastore.memory.records

/** An ordered collection whose forks share immutable nodes. Rank is kept with each subtree. */
internal class PersistentRecordList<T> private constructor(private var root: Node<T>?) : AbstractMutableList<T>() {
    constructor() : this(null)

    private class Node<T>(val value: T, val left: Node<T>? = null, val right: Node<T>? = null) {
        val size: Int = 1 + left.size + right.size
        val height: Int = 1 + maxOf(left.height, right.height)
    }

    override val size get() = root.size

    override fun get(index: Int): T {
        checkElementIndex(index)
        var node = checkNotNull(root)
        var rank = index
        while (true) {
            val leftSize = node.left.size
            when {
                rank < leftSize -> node = checkNotNull(node.left)
                rank == leftSize -> return node.value
                else -> {
                    rank -= leftSize + 1
                    node = checkNotNull(node.right)
                }
            }
        }
    }

    fun binarySearch(compare: (T) -> Int): Int {
        var node = root
        var offset = 0
        while (node != null) {
            val rank = offset + node.left.size
            val order = compare(node.value)
            if (order == 0) return rank
            if (order < 0) {
                offset = rank + 1
                node = node.right
            } else {
                node = node.left
            }
        }
        return -offset - 1
    }

    fun find(compare: (T) -> Int): T? {
        var node = root
        while (node != null) {
            val order = compare(node.value)
            if (order == 0) return node.value
            node = if (order < 0) node.right else node.left
        }
        return null
    }

    /** Iterate a bounded range without looking up each record by rank. */
    fun iterateFrom(index: Int, reverse: Boolean = false): Iterator<T> {
        if (index !in indices) return emptyList<T>().iterator()
        val pending = ArrayDeque<Node<T>>()
        var node = root
        var rank = index
        while (node != null) {
            val leftSize = node.left.size
            if (rank == leftSize) {
                pending.addLast(node)
                break
            }
            if (rank < leftSize) {
                if (!reverse) pending.addLast(node)
                node = node.left
            } else {
                if (reverse) pending.addLast(node)
                rank -= leftSize + 1
                node = node.right
            }
        }
        return object : Iterator<T> {
            override fun hasNext() = pending.isNotEmpty()

            override fun next(): T {
                val next = pending.removeLast()
                var child = if (reverse) next.left else next.right
                while (child != null) {
                    pending.addLast(child)
                    child = if (reverse) child.right else child.left
                }
                return next.value
            }
        }
    }

    override fun add(index: Int, element: T) {
        if (index < 0 || index > size) throw IndexOutOfBoundsException("Index: $index, size: $size")
        root = insert(root, index, element)
        modCount++
    }

    override fun removeAt(index: Int): T {
        val previous = get(index)
        root = remove(checkNotNull(root), index)
        modCount++
        return previous
    }

    override fun set(index: Int, element: T): T {
        val previous = get(index)
        root = replace(checkNotNull(root), index, element)
        return previous
    }

    fun fork(): PersistentRecordList<T> = PersistentRecordList(root)

    private fun checkElementIndex(index: Int) {
        if (index !in indices) throw IndexOutOfBoundsException("Index: $index, size: $size")
    }

    private fun insert(node: Node<T>?, index: Int, element: T): Node<T> {
        if (node == null) return Node(element)
        val leftSize = node.left.size
        return if (index <= leftSize) balanced(node.value, insert(node.left, index, element), node.right)
        else balanced(node.value, node.left, insert(node.right, index - leftSize - 1, element))
    }

    private fun remove(node: Node<T>, index: Int): Node<T>? {
        val leftSize = node.left.size
        val right = node.right
        return when {
            index < leftSize -> balanced(node.value, remove(checkNotNull(node.left), index), right)
            index > leftSize -> balanced(node.value, node.left, remove(checkNotNull(right), index - leftSize - 1))
            right == null -> node.left
            node.left == null -> right
            else -> {
                var first: Node<T> = right
                while (true) first = first.left ?: break
                balanced(first.value, node.left, remove(right, 0))
            }
        }
    }

    private fun replace(node: Node<T>, index: Int, element: T): Node<T> {
        val leftSize = node.left.size
        return when {
            index < leftSize -> Node(node.value, replace(checkNotNull(node.left), index, element), node.right)
            index > leftSize -> Node(node.value, node.left, replace(checkNotNull(node.right), index - leftSize - 1, element))
            else -> Node(element, node.left, node.right)
        }
    }

    private fun balanced(value: T, left: Node<T>?, right: Node<T>?): Node<T> {
        if (left != null && left.height > right.height + 1) {
            val middle = left.right
            if (middle != null && middle.height > left.left.height) {
                return Node(middle.value, Node(left.value, left.left, middle.left), Node(value, middle.right, right))
            }
            return Node(left.value, left.left, Node(value, middle, right))
        }
        if (right != null && right.height > left.height + 1) {
            val middle = right.left
            if (middle != null && middle.height > right.right.height) {
                return Node(middle.value, Node(value, left, middle.left), Node(right.value, middle.right, right.right))
            }
            return Node(right.value, Node(value, left, middle), right.right)
        }
        return Node(value, left, right)
    }

    private companion object {
        val Node<*>?.size: Int get() = this?.size ?: 0
        val Node<*>?.height: Int get() = this?.height ?: 0
    }
}
