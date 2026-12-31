package top.e404.emorepo.protocol.usage

data class UsageKey(
    val packageName: String,
    val name: String,
) : Comparable<UsageKey> {
    override fun compareTo(other: UsageKey): Int =
        compareValuesBy(this, other, UsageKey::packageName, UsageKey::name)
}

data class UsageEventRecord(
    val packageName: String,
    val name: String,
    val time: Long,
)

data class UsageMonthRecord(
    val packageName: String,
    val name: String,
    val month: String,
    val count: Long,
)

data class UsageDeviceHistory(
    val months: List<UsageMonthRecord> = emptyList(),
    val events: List<UsageEventRecord> = emptyList(),
) {
    val isEmpty: Boolean
        get() = months.isEmpty() && events.isEmpty()
}
