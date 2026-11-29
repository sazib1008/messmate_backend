package com.example.messmate_backend.service

import com.example.messmate_backend.entity.DiningCycle
import com.example.messmate_backend.engine.CycleTimeline
import com.example.messmate_backend.model.enums.MembershipStatus
import com.example.messmate_backend.model.enums.MessPhase
import com.example.messmate_backend.repository.CyclePausedDayRepository
import com.example.messmate_backend.repository.DiningCycleRepository
import com.example.messmate_backend.repository.MessMembershipRepository
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.time.LocalDate
import java.time.ZoneId

data class MessPhaseInfo(
    val phase: MessPhase,
    val startDate: LocalDate,
    val endDate: LocalDate,
    val passiveStartDate: LocalDate,
    val cycle: DiningCycle
)

@Service
class MessPhaseService(
    private val diningCycleRepository: DiningCycleRepository,
    private val cyclePausedDayRepository: CyclePausedDayRepository
) {
    private val dhakaZone: ZoneId = ZoneId.of("Asia/Dhaka")

    companion object {
        /**
         * Single source of truth for Mess lifecycle phase calculation.
         * SETUP:   today < startDate
         * ACTIVE:  startDate <= today <= endDate
         * PASSIVE: today > endDate
         */
        fun computeMessPhase(today: LocalDate, startDate: LocalDate, endDate: LocalDate): MessPhase {
            return when {
                today.isBefore(startDate) -> MessPhase.SETUP
                !today.isAfter(endDate) -> MessPhase.ACTIVE
                else -> MessPhase.PASSIVE
            }
        }
    }

    fun todayDhaka(): LocalDate = LocalDate.now(dhakaZone)

    fun getPhaseInfo(messId: String): MessPhaseInfo {
        val cycles = diningCycleRepository.findAllByMessIdOrderByCycleNumberDesc(messId)
        val cycle = cycles.firstOrNull()
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "No dining cycle found for Mess: $messId")

        val pausedDates = cyclePausedDayRepository.findAllByCycleId(cycle.id)
            .filter { it.session == null }
            .map { it.pausedDate }
            .toSet()

        val endDate = CycleTimeline(
            startDate = cycle.startDate,
            targetActiveDays = cycle.targetActiveDays,
            pausedDates = pausedDates
        ).calculateScheduledEndDate()

        val today = todayDhaka()
        val phase = computeMessPhase(today, cycle.startDate, endDate)

        return MessPhaseInfo(
            phase = phase,
            startDate = cycle.startDate,
            endDate = endDate,
            passiveStartDate = endDate.plusDays(1),
            cycle = cycle
        )
    }

    fun getPhase(messId: String): MessPhase = getPhaseInfo(messId).phase

    /**
     * Enforces the "at most 1 SETUP-or-ACTIVE mess at a time" rule, using joinDate & endDate.
     * - PASSIVE messes are unlimited and never block.
     * - SETUP mess blocks joining/creating another mess.
     * - ACTIVE mess blocks unless today == endDate (the 30th active day), in which case
     *   effectiveJoinDate = max(targetStartDate, endDate + 1 day).
     */
    fun resolveJoinEligibility(
        userId: String,
        targetStartDate: LocalDate,
        membershipRepository: MessMembershipRepository
    ): LocalDate {
        val today = todayDhaka()
        var effectiveJoinDate = targetStartDate

        val activeMemberships = membershipRepository.findAllByUserId(userId)
            .filter { it.status == MembershipStatus.ACTIVE }
            .filter { it.leaveDate == null || !it.leaveDate!!.toLocalDate().isBefore(today) }

        for (m in activeMemberships) {
            val info = try {
                getPhaseInfo(m.messId)
            } catch (_: Exception) {
                continue
            }
            when (info.phase) {
                MessPhase.SETUP -> throw ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "You are already a member of a mess in SETUP phase."
                )
                MessPhase.ACTIVE -> {
                    if (today != info.endDate) {
                        throw ResponseStatusException(
                            HttpStatus.BAD_REQUEST,
                            "You are already in an ACTIVE mess until ${info.endDate}. You can join a new mess on the last day (${info.endDate}) or after it becomes PASSIVE."
                        )
                    }
                    val nextDay = info.endDate.plusDays(1)
                    if (nextDay.isAfter(effectiveJoinDate)) {
                        effectiveJoinDate = nextDay
                    }
                }
                MessPhase.PASSIVE -> { /* unlimited PASSIVE messes allowed */ }
            }
        }
        return effectiveJoinDate
    }
}
