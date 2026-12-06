package maryk.foundationdb

expect class FDB {
    fun getAPIVersion(): Int
    fun options(): NetworkOptions
    fun open(): Database
    fun open(clusterFilePath: String): Database
    /** Open a database with an event keeper inherited by its transactions. Null uses the default cluster file. */
    fun open(clusterFilePath: String? = null, events: EventKeeper): Database
    /** Enable warnings for unclosed resources detected by the runtime. Closing resources remains explicit. */
    fun setUnclosedWarning(enabled: Boolean)
    fun startNetwork()
    fun stopNetwork()
    fun shutdown()

    companion object {
        fun isAPIVersionSelected(): Boolean
        fun instance(): FDB
        fun selectAPIVersion(version: Int): FDB
    }
}
