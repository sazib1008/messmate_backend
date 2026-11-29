package com.example.messmate_backend.service

import com.example.messmate_backend.entity.*
import com.example.messmate_backend.model.enums.MealSession
import com.example.messmate_backend.model.enums.MealStatus
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.LocalDate

data class EffectiveMealStatusResult(
    val status: MealStatus,
    val unitValue: BigDecimal,
    val isAutoCarried: Boolean = false,
    val isExplicit: Boolean = false,
    val reason: String? = null
)

@Service
class EffectiveMealService {

    /**
     * Resolves the single source of truth for a member's sticky meal status on a given date and session.
     *
     * Sticky Meal Rules (per cycle):
     * a. date < member.joinDate or date > member.leaveDate -> OFF (0 units)
     * b. date in cycle's paused days (whole day or matching session) -> OFF (0 units)
     *    (pausing does NOT break the sticky chain; subsequent active days resume the sticky state)
     * c. forCalculation == true && date > asOfDate -> OFF (0 units, future dates do not affect active rate)
     * d. session disabled in the mess config -> OFF (0 units)
     * e. otherwise state = most recent MANUAL row (isAutoCarried = false) for that member+session
     *    on a date <= targetDate within the SAME cycle. If none exists: ON (initial default).
     *    Rows with isAutoCarried = true are legacy rows and ignored.
     * f. units = multiplier applied to resolved ON status.
     */
    fun getEffectiveMealStatus(
        member: MessMembership,
        date: LocalDate,
        session: MealSession,
        cycleConfig: CycleConfiguration?,
        diningConfig: DiningConfiguration?,
        pausedDays: List<CyclePausedDay>,
        manualRowsInCycle: List<DailyMealStatus> = emptyList(),
        persistedRow: DailyMealStatus? = null,
        forCalculation: Boolean = false,
        asOfDate: LocalDate = LocalDate.now()
    ): EffectiveMealStatusResult {
        // a. Bound to member membership tenure
        val joinLocalDate = member.joinDate.toLocalDate()
        if (date.isBefore(joinLocalDate)) {
            return EffectiveMealStatusResult(
                status = MealStatus.OFF,
                unitValue = BigDecimal.ZERO,
                isAutoCarried = false,
                isExplicit = false,
                reason = "Prior to join date ($joinLocalDate)"
            )
        }

        val leaveLocalDate = member.leaveDate?.toLocalDate()
        if (leaveLocalDate != null && date.isAfter(leaveLocalDate)) {
            return EffectiveMealStatusResult(
                status = MealStatus.OFF,
                unitValue = BigDecimal.ZERO,
                isAutoCarried = false,
                isExplicit = false,
                reason = "After leave date ($leaveLocalDate)"
            )
        }

        // b. Bound to cycle paused days (whole day or session-specific)
        val isPaused = pausedDays.any { it.pausedDate == date && (it.session == null || it.session == session) }
        if (isPaused) {
            return EffectiveMealStatusResult(
                status = MealStatus.OFF,
                unitValue = BigDecimal.ZERO,
                isAutoCarried = false,
                isExplicit = false,
                reason = "Cycle paused for $session on $date"
            )
        }

        // c. For calculation: future dates (> asOfDate) must not affect active rate
        if (forCalculation && date.isAfter(asOfDate)) {
            return EffectiveMealStatusResult(
                status = MealStatus.OFF,
                unitValue = BigDecimal.ZERO,
                isAutoCarried = false,
                isExplicit = false,
                reason = "Future pre-booking excluded from active calculation rate"
            )
        }

        // d. Check if session is enabled
        val isEnabled = when (session) {
            MealSession.BREAKFAST -> cycleConfig?.breakfastEnabled ?: (diningConfig?.defaultBreakfastOn ?: false)
            MealSession.LUNCH -> cycleConfig?.lunchEnabled ?: true
            MealSession.DINNER -> cycleConfig?.dinnerEnabled ?: true
        }

        if (!isEnabled) {
            return EffectiveMealStatusResult(
                status = MealStatus.OFF,
                unitValue = BigDecimal.ZERO,
                isAutoCarried = false,
                isExplicit = false,
                reason = "Session $session is disabled"
            )
        }

        val multiplier = when (session) {
            MealSession.BREAKFAST -> cycleConfig?.breakfastMultiplier ?: BigDecimal("0.50")
            MealSession.LUNCH -> cycleConfig?.lunchMultiplier ?: BigDecimal("1.00")
            MealSession.DINNER -> cycleConfig?.dinnerMultiplier ?: BigDecimal("1.00")
        }

        // e. Sticky state resolution:
        // Find most recent manual row (isAutoCarried == false) in the cycle on or before target date
        val relevantRow = if (manualRowsInCycle.isNotEmpty()) {
            manualRowsInCycle
                .filter { it.session == session && !it.isAutoCarried && !it.date.isAfter(date) }
                .maxByOrNull { it.date }
        } else if (persistedRow != null && !persistedRow.isAutoCarried && !persistedRow.date.isAfter(date)) {
            persistedRow
        } else {
            null
        }

        val resolvedStatus = relevantRow?.status ?: MealStatus.ON
        val isExplicit = (relevantRow != null && relevantRow.date.isEqual(date))

        return if (resolvedStatus == MealStatus.ON) {
            EffectiveMealStatusResult(
                status = MealStatus.ON,
                unitValue = multiplier,
                isAutoCarried = false,
                isExplicit = isExplicit
            )
        } else {
            EffectiveMealStatusResult(
                status = MealStatus.OFF,
                unitValue = BigDecimal.ZERO,
                isAutoCarried = false,
                isExplicit = isExplicit
            )
        }
    }

    /**
     * Efficiently calculates total meal units for a member across a dining cycle up to asOfDate.
     * Sweeps through the date range in O(Days + Rows) without running any per-day DB queries.
     * Paused days count as 0 units but do NOT break the sticky chain.
     */
    fun calculateMemberCycleMealUnits(
        member: MessMembership,
        cycle: DiningCycle,
        cycleConfig: CycleConfiguration?,
        diningConfig: DiningConfiguration?,
        pausedDays: List<CyclePausedDay>,
        manualRowsInCycle: List<DailyMealStatus>,
        asOfDate: LocalDate
    ): BigDecimal {
        val combinedRule = cycleConfig?.combinedSessionRule ?: "SEPARATE"
        val breakfastMultiplier = cycleConfig?.breakfastMultiplier ?: BigDecimal("0.50")
        val lunchMultiplier = cycleConfig?.lunchMultiplier ?: BigDecimal("1.00")
        val dinnerMultiplier = cycleConfig?.dinnerMultiplier ?: BigDecimal("1.00")

        val breakfastEnabled = cycleConfig?.breakfastEnabled ?: (diningConfig?.defaultBreakfastOn ?: false)
        val lunchEnabled = cycleConfig?.lunchEnabled ?: true
        val dinnerEnabled = cycleConfig?.dinnerEnabled ?: true

        // Filter only manual user rows (ignore legacy isAutoCarried = true)
        val rowsBySession = manualRowsInCycle
            .filter { !it.isAutoCarried }
            .groupBy { it.session }
            .mapValues { (_, rows) -> rows.sortedBy { it.date } }

        var currentBreakfastStatus = MealStatus.ON
        var currentLunchStatus = MealStatus.ON
        var currentDinnerStatus = MealStatus.ON

        var bIdx = 0
        var lIdx = 0
        var dIdx = 0

        val bRows = rowsBySession[MealSession.BREAKFAST] ?: emptyList()
        val lRows = rowsBySession[MealSession.LUNCH] ?: emptyList()
        val dRows = rowsBySession[MealSession.DINNER] ?: emptyList()

        var totalUnits = BigDecimal.ZERO
        val cycleEnd = cycle.scheduledEndDate
        val evaluationEnd = if (asOfDate.isBefore(cycleEnd)) asOfDate else cycleEnd

        val joinDate = member.joinDate.toLocalDate()
        val leaveDate = member.leaveDate?.toLocalDate()

        var cursor = cycle.startDate
        while (!cursor.isAfter(evaluationEnd)) {
            val date = cursor
            cursor = cursor.plusDays(1)

            // Advance sticky states if a manual row was recorded on or before this date
            while (bIdx < bRows.size && !bRows[bIdx].date.isAfter(date)) {
                currentBreakfastStatus = bRows[bIdx].status
                bIdx++
            }
            while (lIdx < lRows.size && !lRows[lIdx].date.isAfter(date)) {
                currentLunchStatus = lRows[lIdx].status
                lIdx++
            }
            while (dIdx < dRows.size && !dRows[dIdx].date.isAfter(date)) {
                currentDinnerStatus = dRows[dIdx].status
                dIdx++
            }

            // Guard: member tenure bounds
            if (date.isBefore(joinDate)) continue
            if (leaveDate != null && date.isAfter(leaveDate)) continue

            // Guard: paused days (whole day or session-specific). Note: units = 0, but sticky chain is preserved!
            val wholeDayPaused = pausedDays.any { it.pausedDate == date && it.session == null }
            if (wholeDayPaused) continue

            val bPaused = pausedDays.any { it.pausedDate == date && it.session == MealSession.BREAKFAST }
            val lPaused = pausedDays.any { it.pausedDate == date && it.session == MealSession.LUNCH }
            val dPaused = pausedDays.any { it.pausedDate == date && it.session == MealSession.DINNER }

            val hasBreakfast = breakfastEnabled && !bPaused && currentBreakfastStatus == MealStatus.ON
            val hasLunch = lunchEnabled && !lPaused && currentLunchStatus == MealStatus.ON
            val hasDinner = dinnerEnabled && !dPaused && currentDinnerStatus == MealStatus.ON

            when (combinedRule) {
                "LUNCH_DINNER_COMBINED" -> {
                    if (hasBreakfast) totalUnits = totalUnits.add(breakfastMultiplier)
                    if (hasLunch && hasDinner) {
                        totalUnits = totalUnits.add(BigDecimal("1.00"))
                    } else if (hasLunch) {
                        totalUnits = totalUnits.add(lunchMultiplier)
                    } else if (hasDinner) {
                        totalUnits = totalUnits.add(dinnerMultiplier)
                    }
                }
                "FULL_DAY" -> {
                    if (hasBreakfast || hasLunch || hasDinner) {
                        totalUnits = totalUnits.add(BigDecimal("1.00"))
                    }
                }
                else -> {
                    // SEPARATE
                    if (hasBreakfast) totalUnits = totalUnits.add(breakfastMultiplier)
                    if (hasLunch) totalUnits = totalUnits.add(lunchMultiplier)
                    if (hasDinner) totalUnits = totalUnits.add(dinnerMultiplier)
                }
            }
        }

        return totalUnits
    }
}
