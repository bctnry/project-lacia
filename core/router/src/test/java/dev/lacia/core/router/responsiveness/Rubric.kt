package dev.lacia.core.router.responsiveness

import java.io.File

/**
 * The suite's scorecard.
 *
 * Three kinds of row:
 *  - [check] must pass; a failure is a regression to fix.
 *  - [knownGap] documents behaviour the prototype asks for but the implementation does not do
 *    yet. It may fail without failing the build; if it starts passing the report says FIXED, so
 *    the gap can be promoted to a [check].
 *  - [note] records what the suite cannot cover (the voice pipeline needs the ASR stack).
 */
class Rubric(private val reportFile: File) {

    private enum class Kind { CHECK, KNOWN_GAP, NOTE }

    private data class Row(
        val name: String,
        val ok: Boolean,
        val kind: Kind,
        val detail: String,
    )

    private val rows = ArrayList<Row>()

    fun check(name: String, ok: Boolean, detail: String = "") {
        rows.add(Row(name, ok, Kind.CHECK, detail))
    }

    fun knownGap(name: String, fixed: Boolean, detail: String = "") {
        rows.add(Row(name, fixed, Kind.KNOWN_GAP, detail))
    }

    fun note(name: String, detail: String) {
        rows.add(Row(name, false, Kind.NOTE, detail))
    }

    /** Writes the report, prints it, and returns true when no [check] failed. */
    fun finish(): Boolean {
        val unexpected = rows.count { it.kind == Kind.CHECK && !it.ok }
        val passed = rows.count { it.kind == Kind.CHECK && it.ok }
        val gaps = rows.count { it.kind == Kind.KNOWN_GAP && !it.ok }
        val fixed = rows.count { it.kind == Kind.KNOWN_GAP && it.ok }

        val report = StringBuilder()
        report.appendLine("voice responsiveness suite")
        report.appendLine("==========================")
        report.appendLine()
        for (row in rows) {
            val tag = when {
                row.kind == Kind.NOTE -> "NOTE "
                row.kind == Kind.KNOWN_GAP && row.ok -> "FIXED"
                row.kind == Kind.KNOWN_GAP -> "XFAIL"
                row.ok -> "PASS "
                else -> "FAIL "
            }
            report.append(tag).append("  ").append(row.name)
            if (row.detail.isNotBlank()) report.append(" — ").append(row.detail)
            report.appendLine()
        }
        report.appendLine()
        report.appendLine(
            "summary: $passed pass, $unexpected fail, $gaps known gap(s), $fixed fixed",
        )
        if (fixed > 0) {
            report.appendLine(
                "note: $fixed known gap(s) now pass — promote them from knownGap() to check().",
            )
        }

        val text = report.toString()
        reportFile.parentFile?.mkdirs()
        reportFile.writeText(text)
        println(text)
        return unexpected == 0
    }
}
