package ru.ruscrafting.farms.domain

/** One ArcEcoJobs MAX snapshot. MONEY and XP can have different scopes and deadlines. */
data class WorksiteJobBoost(
    val moneyPercent: Int,
    val experiencePercent: Int,
    val moneyUntil: Long,
    val experienceUntil: Long,
) {
    fun valid(): Boolean = moneyPercent in 100..1_000 && experiencePercent in 100..1_000 &&
        moneyUntil >= 0 && experienceUntil >= 0 &&
        (moneyPercent == 100 || moneyUntil > 0) && (experiencePercent == 100 || experienceUntil > 0)

    fun applyTo(grant: PendingFarmReward, now: Long): PendingFarmReward {
        val ordinary = grant.moneyCents - grant.workerBonusCents
        val money = if (now < moneyUntil) ordinary * moneyPercent / 100 else ordinary
        val xp = if (now < experienceUntil) grant.experience * experiencePercent / 100 else grant.experience
        return grant.copy(
            moneyCents = grant.workerBonusCents + money.coerceAtMost(MAX_ORDINARY_CENTS),
            experience = xp.coerceAtMost(MAX_EXPERIENCE),
        )
    }

    companion object {
        const val MAX_ORDINARY_CENTS = 100_000_000L
        const val MAX_EXPERIENCE = 10_000
    }
}
