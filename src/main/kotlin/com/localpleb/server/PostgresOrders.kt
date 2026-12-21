package com.localpleb.server

import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Local peer authentication. Keep the snapshot out of arguments, logs and temporary CSV files. */
internal class PostgresOrders(private val socket: Path) {
    private var exported: List<CsvOrder>? = null
    private val merge = checkNotNull(javaClass.getResource("/merge_orders.sql")).readText()

    init {
        require(socket.isAbsolute && ',' !in socket.toString())
    }

    fun update(orders: List<CsvOrder>) {
        if (orders == exported) return
        val builder = ProcessBuilder(
            "psql", "-X", "-w", "-qAt", "-h", socket.toString(), "-p", "5432", "-d", "postgres",
            "-v", "ON_ERROR_STOP=1", "--single-transaction", "-f", "-"
        ).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment().apply {
            clear()
            put("PGCONNECT_TIMEOUT", "5")
            put("PGOPTIONS", "-c statement_timeout=15000 -c lock_timeout=5000 -c search_path=pg_catalog,pg_temp")
        }
        val process = builder.start()
        try {
            process.outputStream.bufferedWriter().use { input ->
                input.appendLine("SELECT pg_advisory_xact_lock(hashtext('localpleb.orders.migrate'));")
                input.appendLine("CREATE TEMP TABLE incoming (LIKE localpleb.orders INCLUDING CONSTRAINTS) ON COMMIT DROP;")
                input.appendLine("\\copy incoming FROM stdin WITH (FORMAT csv)")
                for (order in orders) {
                    val row = order.row()
                    require(row.none { it == '\r' || it == '\n' || it == '\\' })
                    input.appendLine(row)
                }
                input.appendLine("\\.")
                input.appendLine(merge)
            }
            check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0)
            exported = orders
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
