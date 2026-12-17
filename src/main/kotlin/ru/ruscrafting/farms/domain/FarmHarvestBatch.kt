package ru.ruscrafting.farms.domain

/** One view of the existing order counters. Rejoining, skips and crop changes never start a second quota. */
internal data class FarmHarvestBatch private constructor(
    val number: Int,
    val count: Int,
    val collected: Int,
    val size: Int,
    val finished: Int,
) {
    // The four physical stacks appear at the first full batch, then grow with the order.
    val cartStacks: Int get() = ((finished.toLong() * 4 + count - 1) / count).toInt()

    companion object {
        fun at(done: Int, total: Int): FarmHarvestBatch {
            require(total > 0)
            val amount = done.coerceIn(0, total)
            // Divide evenly, near 128 crops each. A short last batch is avoided by sharing the remainder.
            val minimum = (total - 1) / 150 + 1
            val count = ((total.toLong() + 64) / 128).toInt().coerceIn(minimum, maxOf(minimum, total / 100))
            val finished = (amount.toLong() * count / total).toInt()
            val index = finished.coerceAtMost(count - 1)
            fun boundary(n: Int) = ((n.toLong() * total + count - 1) / count).toInt()
            val start = boundary(index)
            return FarmHarvestBatch(index + 1, count, amount - start, boundary(index + 1) - start, finished)
        }
    }
}
