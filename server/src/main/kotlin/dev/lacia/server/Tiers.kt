package dev.lacia.server

/**
 * Account tiers (the subscription stub grown teeth): a named plan with a daily model-call
 * quota — every metered call (decide and gateway alike) counts toward it.
 *
 * Definitions come from `LACIA_TIERS` as a comma list of `name:quota` (`-1` = unlimited),
 * falling back to the defaults below. The *default tier* new accounts start on is
 * `LACIA_DEFAULT_TIER`. Quotas are enforced per UTC day against `usage_records`.
 *
 * A `bench` tier ships with the defaults so tests and CI can pin a small quota without
 * inventing data; production deployments simply never assign it.
 */
object Plans {

    data class Tier(val name: String, val dailyQuota: Int)

    private fun parse(raw: String?): List<Tier> =
        (raw ?: "free:200,standard:2000,pro:20000,bench:3")
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { entry ->
                val name = entry.substringBefore(':').trim()
                val quota = entry.substringAfter(':', "").trim()
                if (name.isEmpty() || quota.isEmpty()) {
                    null
                } else {
                    Tier(name = name, dailyQuota = if (quota == "-1") -1 else quota.toIntOrNull() ?: 200)
                }
            }

    val ALL: List<Tier> = parse(System.getenv("LACIA_TIERS"))

    val DEFAULT_TIER: String = System.getenv("LACIA_DEFAULT_TIER")?.takeIf { it.isNotBlank() } ?: "free"

    fun byName(name: String?): Tier? = ALL.firstOrNull { it.name == name }

    /** The effective tier for a stored plan name: unknown or legacy values map to the default. */
    fun effective(storedPlan: String?): Tier = effective(storedPlan, ALL, DEFAULT_TIER)

    /**
     * The same resolution against an explicit tier list, which is how the live server reads
     * the admin console's stored plan instead of the process-start env value.
     */
    fun effective(storedPlan: String?, tiers: List<Tier>, defaultName: String): Tier =
        tiers.firstOrNull { it.name == storedPlan }
            ?: tiers.firstOrNull { it.name == defaultName }
            ?: tiers.first()

    fun names(): List<String> = ALL.map { it.name }
}
