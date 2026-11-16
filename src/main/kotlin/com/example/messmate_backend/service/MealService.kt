package com.example.messmate_backend.service

import com.example.messmate_backend.dto.BookGuestMealRequest
import com.example.messmate_backend.dto.DailyMealStatusDto
import com.example.messmate_backend.dto.ManagerMealOverrideRequest
import com.example.messmate_backend.dto.ToggleMealRequest
import com.example.messmate_backend.entity.DailyMealStatus
import com.example.messmate_backend.entity.GuestMeal
import com.example.messmate_backend.model.enums.CycleStatus
import com.example.messmate_backend.model.enums.MealSession
import com.example.messmate_backend.model.enums.MealStatus
import com.example.messmate_backend.model.enums.MembershipStatus
import com.example.messmate_backend.model.enums.UserRole
import com.example.messmate_backend.repository.*
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

data class GuestMealDto(
    val id: String,
    val date: LocalDate,
    val session: MealSession,
    val guestCount: Int,
    val mealUnits: BigDecimal,
    val guestName: String?,
    val notes: String?,
    val totalCost: BigDecimal?
)

@Service
class MealService(
    private val dailyMealStatusRepository: DailyMealStatusRepository,
    private val guestMealRepository: GuestMealRepository,
    private val membershipRepository: MessMembershipRepository,
    private val diningConfigRepository: DiningConfigurationRepository,
    private val sessionConfigRepository: MealSessionConfigRepository,
    private val diningCycleRepository: DiningCycleRepository,
    private val cycleConfigRepository: CycleConfigurationRepository,
    private val cyclePausedDayRepository: CyclePausedDayRepository,
    private val userRepository: UserRepository,
    private val effectiveMealService: EffectiveMealService
) {

    private val logger = LoggerFactory.getLogger(MealService::class.java)
    private val dhakaZone = ZoneId.of("Asia/Dhaka")

    fun parseCutoffTime(cutoffTimeStr: String): LocalTime {
        val trimmed = cutoffTimeStr.trim()
        val formatter = java.time.format.DateTimeFormatterBuilder()
            .appendPattern("[HH:mm][H:mm]")
            .toFormatter()
        return try {
            LocalTime.parse(trimmed, formatter)
        } catch (e: Exception) {
            LocalTime.of(12, 0)
        }
    }

    @Transactional
    fun toggleMeal(userEmail: String, request: ToggleMealRequest): DailyMealStatusDto {
        val user = userRepository.findByEmail(userEmail)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "User not found") }

        val membership = membershipRepository.findByUserIdAndStatus(user.id, MembershipStatus.ACTIVE)
            .orElseThrow { ResponseStatusException(HttpStatus.FORBIDDEN, "No active Meal membership found") }

        // Rule 5: Chef cannot book or toggle meals
        if (membership.role == UserRole.CHEF) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Chefs cannot book or toggle meals")
        }

        val messId = membership.messId
        val today = LocalDate.now(dhakaZone)
        val session = request.session

        // Change A & G: Members cannot pick a date; toggle API rejects a request that includes a date
        if (request.date != null) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Members cannot select dates. Meal toggles apply immediately (before cutoff) or from tomorrow (after cutoff)."
            )
        }

        val cycle = diningCycleRepository.findFirstByMessIdAndStatus(messId, CycleStatus.ACTIVE)
            .orElseGet {
                diningCycleRepository.findFirstByMessIdAndStatus(messId, CycleStatus.EXPIRING)
                    .orElseThrow { ResponseStatusException(HttpStatus.BAD_REQUEST, "No active dining cycle in this mess. Wait for owner to start next cycle.") }
            }

        // Fetch cutoff time & unit value
        val cycleConfig = cycleConfigRepository.findByCycleId(cycle.id).orElse(null)
        val isEnabled: Boolean
        val cutoffTimeStr: String
        val unitVal: BigDecimal

        if (cycleConfig != null) {
            when (session) {
                MealSession.BREAKFAST -> {
                    isEnabled = cycleConfig.breakfastEnabled
                    cutoffTimeStr = cycleConfig.breakfastCutoff
                    unitVal = cycleConfig.breakfastMultiplier
                }
                MealSession.LUNCH -> {
                    isEnabled = cycleConfig.lunchEnabled
                    cutoffTimeStr = cycleConfig.lunchCutoff
                    unitVal = cycleConfig.lunchMultiplier
                }
                MealSession.DINNER -> {
                    isEnabled = cycleConfig.dinnerEnabled
                    cutoffTimeStr = cycleConfig.dinnerCutoff
                    unitVal = cycleConfig.dinnerMultiplier
                }
            }
        } else {
            val diningConfig = diningConfigRepository.findByMessId(messId)
                .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Dining configuration not found") }
            val sessionConfig = sessionConfigRepository.findByDiningConfigIdAndSession(diningConfig.id, session)
                .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Session config not found") }
            isEnabled = sessionConfig.isEnabled
            cutoffTimeStr = sessionConfig.cutoffTime
            unitVal = sessionConfig.unitValue
        }

        if (!isEnabled) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "$session is currently disabled for this Meal")
        }

        val cutoff = parseCutoffTime(cutoffTimeStr)
        val now = LocalTime.now(dhakaZone)
        val isCutoffPassed = !now.isBefore(cutoff)

        // Load all existing manual rows in this cycle for this user
        val manualRowsInCycle = dailyMealStatusRepository.findAllByUserIdAndCycleIdOrderByDateAsc(user.id, cycle.id)
            .filter { !it.isAutoCarried }

        val todayEffective = effectiveMealService.getEffectiveMealStatus(
            member = membership,
            date = today,
            session = session,
            cycleConfig = cycleConfig,
            diningConfig = diningConfigRepository.findByMessId(messId).orElse(null),
            pausedDays = cyclePausedDayRepository.findAllByCycleId(cycle.id),
            manualRowsInCycle = manualRowsInCycle,
            forCalculation = false
        )

        val tomorrow = today.plusDays(1)
        val statusRecord: DailyMealStatus
        val effectiveFrom: LocalDate
        val pendingState: MealStatus?
        val currentStateToday: MealStatus

        if (!isCutoffPassed) {
            // Before cutoff -> applies immediately from today
            effectiveFrom = today
            currentStateToday = request.status
            pendingState = null

            // Delete any later manual rows in the cycle for this session to keep one clean timeline
            dailyMealStatusRepository.deleteAllByUserIdAndCycleIdAndSessionAndDateGreaterThan(user.id, cycle.id, session, today)

            val existing = dailyMealStatusRepository.findByUserIdAndDateAndSession(user.id, today, session)
            statusRecord = if (existing.isPresent) {
                val curr = existing.get()
                curr.status = request.status
                curr.unitValue = unitVal
                curr.isAutoCarried = false
                dailyMealStatusRepository.save(curr)
            } else {
                dailyMealStatusRepository.save(
                    DailyMealStatus(
                        cycleId = cycle.id,
                        messId = messId,
                        userId = user.id,
                        date = today,
                        session = session,
                        status = request.status,
                        unitValue = unitVal,
                        isAutoCarried = false
                    )
                )
            }
        } else {
            // After cutoff -> applies from tomorrow (today remains locked at current value)
            effectiveFrom = tomorrow
            currentStateToday = todayEffective.status

            if (request.status == currentStateToday) {
                // Toggling back to today's state deletes the pending tomorrow row
                dailyMealStatusRepository.deleteByUserIdAndCycleIdAndDateAndSession(user.id, cycle.id, tomorrow, session)
                dailyMealStatusRepository.deleteAllByUserIdAndCycleIdAndSessionAndDateGreaterThan(user.id, cycle.id, session, tomorrow)
                pendingState = null
                val existing = dailyMealStatusRepository.findByUserIdAndDateAndSession(user.id, today, session)
                statusRecord = existing.orElseGet {
                    DailyMealStatus(
                        cycleId = cycle.id,
                        messId = messId,
                        userId = user.id,
                        date = today,
                        session = session,
                        status = currentStateToday,
                        unitValue = unitVal,
                        isAutoCarried = false
                    )
                }
            } else {
                // Switched state from tomorrow -> insert or update pending tomorrow row
                dailyMealStatusRepository.deleteAllByUserIdAndCycleIdAndSessionAndDateGreaterThan(user.id, cycle.id, session, tomorrow)
                val existing = dailyMealStatusRepository.findByUserIdAndDateAndSession(user.id, tomorrow, session)
                statusRecord = if (existing.isPresent) {
                    val curr = existing.get()
                    curr.status = request.status
                    curr.unitValue = unitVal
                    curr.isAutoCarried = false
                    dailyMealStatusRepository.save(curr)
                } else {
                    dailyMealStatusRepository.save(
                        DailyMealStatus(
                            cycleId = cycle.id,
                            messId = messId,
                            userId = user.id,
                            date = tomorrow,
                            session = session,
                            status = request.status,
                            unitValue = unitVal,
                            isAutoCarried = false
                        )
                    )
                }
                pendingState = request.status
            }
        }

        return DailyMealStatusDto(
            id = statusRecord.id,
            date = statusRecord.date,
            session = statusRecord.session,
            status = statusRecord.status,
            unitValue = statusRecord.unitValue,
            isAutoCarried = false,
            currentStateToday = currentStateToday,
            pendingState = pendingState,
            effectiveFrom = effectiveFrom,
            isLocked = isCutoffPassed,
            cutoffTime = cutoffTimeStr,
            overriddenById = statusRecord.overriddenById,
            overriddenAt = statusRecord.overriddenAt,
            message = if (isCutoffPassed) {
                "Cutoff ($cutoffTimeStr Asia/Dhaka) passed. Status for today locked as $currentStateToday. Change to ${request.status} takes effect from tomorrow ($effectiveFrom)."
            } else {
                "Meal status updated to ${request.status} effective today ($effectiveFrom)."
            }
        )
    }

    @Transactional
    fun managerOverrideMeal(managerEmail: String, request: ManagerMealOverrideRequest): DailyMealStatusDto {
        val manager = userRepository.findByEmail(managerEmail)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Manager user not found") }

        val membership = membershipRepository.findById(request.memberId)
            .orElseGet {
                membershipRepository.findByUserIdAndStatus(request.memberId, MembershipStatus.ACTIVE)
                    .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Target member record not found") }
            }

        val managerMembership = membershipRepository.findByMessIdAndUserId(membership.messId, manager.id)
            .orElseThrow { ResponseStatusException(HttpStatus.FORBIDDEN, "You do not belong to this Mess") }

        if (!managerMembership.role.isOwnerOrManager) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Only owners and managers can override member meals")
        }

        if (membership.role == UserRole.CHEF) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Chefs cannot dine or have meal allocations")
        }

        val messId = membership.messId
        val cycle = diningCycleRepository.findFirstByMessIdAndStatus(messId, CycleStatus.ACTIVE)
            .orElseGet {
                diningCycleRepository.findFirstByMessIdAndStatus(messId, CycleStatus.EXPIRING)
                    .orElseThrow { ResponseStatusException(HttpStatus.BAD_REQUEST, "No active dining cycle in this mess") }
            }

        val today = LocalDate.now(dhakaZone)
        val targetDate = request.effectiveFrom ?: today
        val session = request.session

        val cycleConfig = cycleConfigRepository.findByCycleId(cycle.id).orElse(null)
        val unitVal: BigDecimal = when (session) {
            MealSession.BREAKFAST -> cycleConfig?.breakfastMultiplier ?: BigDecimal("0.50")
            MealSession.LUNCH -> cycleConfig?.lunchMultiplier ?: BigDecimal("1.00")
            MealSession.DINNER -> cycleConfig?.dinnerMultiplier ?: BigDecimal("1.00")
        }

        val manualRows = dailyMealStatusRepository.findAllByUserIdAndCycleIdOrderByDateAsc(membership.userId, cycle.id)
            .filter { !it.isAutoCarried }

        val oldEffective = effectiveMealService.getEffectiveMealStatus(
            member = membership,
            date = targetDate,
            session = session,
            cycleConfig = cycleConfig,
            diningConfig = diningConfigRepository.findByMessId(messId).orElse(null),
            pausedDays = cyclePausedDayRepository.findAllByCycleId(cycle.id),
            manualRowsInCycle = manualRows,
            forCalculation = false
        )

        // Delete any later rows in the cycle for this session
        dailyMealStatusRepository.deleteAllByUserIdAndCycleIdAndSessionAndDateGreaterThan(
            membership.userId, cycle.id, session, targetDate
        )

        val existing = dailyMealStatusRepository.findByUserIdAndDateAndSession(membership.userId, targetDate, session)
        val statusRecord = if (existing.isPresent) {
            val curr = existing.get()
            curr.status = request.status
            curr.unitValue = unitVal
            curr.isAutoCarried = false
            curr.overriddenById = manager.id
            curr.overriddenAt = LocalDateTime.now()
            dailyMealStatusRepository.save(curr)
        } else {
            dailyMealStatusRepository.save(
                DailyMealStatus(
                    cycleId = cycle.id,
                    messId = messId,
                    userId = membership.userId,
                    date = targetDate,
                    session = session,
                    status = request.status,
                    unitValue = unitVal,
                    isAutoCarried = false,
                    overriddenById = manager.id,
                    overriddenAt = LocalDateTime.now()
                )
            )
        }

        logger.info("Manager override: manager=${manager.email} targetUser=${membership.userId} session=$session date=$targetDate oldState=${oldEffective.status} newState=${request.status}")

        return DailyMealStatusDto(
            id = statusRecord.id,
            date = statusRecord.date,
            session = statusRecord.session,
            status = statusRecord.status,
            unitValue = statusRecord.unitValue,
            isAutoCarried = false,
            currentStateToday = statusRecord.status,
            effectiveFrom = targetDate,
            overriddenById = manager.id,
            overriddenAt = statusRecord.overriddenAt,
            message = "Manager override applied successfully for ${membership.userId} from $targetDate."
        )
    }

    @Transactional
    fun bookGuestMeal(userEmail: String, request: BookGuestMealRequest): GuestMealDto {
        val user = userRepository.findByEmail(userEmail)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "User not found") }

        val membership = membershipRepository.findByUserIdAndStatus(user.id, MembershipStatus.ACTIVE)
            .orElseThrow { ResponseStatusException(HttpStatus.FORBIDDEN, "No active Meal membership found") }

        val messId = membership.messId
        val mealDate = request.date
        val session = request.session
        val today = LocalDate.now(dhakaZone)

        if (mealDate.isBefore(today)) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot book guest meal for past dates")
        }

        val cycle = diningCycleRepository.findFirstByMessIdAndStatus(messId, CycleStatus.ACTIVE)
            .orElseGet {
                diningCycleRepository.findFirstByMessIdAndStatus(messId, CycleStatus.EXPIRING)
                    .orElseThrow { ResponseStatusException(HttpStatus.BAD_REQUEST, "No active dining cycle in this mess") }
            }

        val pauses = cyclePausedDayRepository.findAllByCycleIdAndPausedDate(cycle.id, mealDate)
        if (pauses.any { it.session == null || it.session == session }) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Dining is paused for $session on $mealDate")
        }

        val cycleConfig = cycleConfigRepository.findByCycleId(cycle.id).orElse(null)
        val cutoffTimeStr: String
        val unitVal: BigDecimal

        if (cycleConfig != null) {
            when (session) {
                MealSession.BREAKFAST -> {
                    cutoffTimeStr = cycleConfig.breakfastCutoff
                    unitVal = cycleConfig.breakfastMultiplier
                }
                MealSession.LUNCH -> {
                    cutoffTimeStr = cycleConfig.lunchCutoff
                    unitVal = cycleConfig.lunchMultiplier
                }
                MealSession.DINNER -> {
                    cutoffTimeStr = cycleConfig.dinnerCutoff
                    unitVal = cycleConfig.dinnerMultiplier
                }
            }
        } else {
            val diningConfig = diningConfigRepository.findByMessId(messId)
                .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Dining configuration not found") }
            val sessionConfig = sessionConfigRepository.findByDiningConfigIdAndSession(diningConfig.id, session)
                .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Session config not found") }
            cutoffTimeStr = sessionConfig.cutoffTime
            unitVal = sessionConfig.unitValue
        }

        if (mealDate.isEqual(today)) {
            val cutoff = parseCutoffTime(cutoffTimeStr)
            val now = LocalTime.now(dhakaZone)
            if (now.isAfter(cutoff)) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Cutoff time for $session has already passed for today")
            }
        }

        val totalUnits = unitVal.multiply(BigDecimal(request.guestCount))

        val guestMeal = GuestMeal(
            cycleId = cycle.id,
            messId = messId,
            hostUserId = user.id,
            date = mealDate,
            session = session,
            guestCount = request.guestCount,
            mealUnits = totalUnits,
            guestName = request.guestName,
            notes = request.notes
        )
        val saved = guestMealRepository.save(guestMeal)

        return GuestMealDto(
            id = saved.id,
            date = saved.date,
            session = saved.session,
            guestCount = saved.guestCount,
            mealUnits = saved.mealUnits,
            guestName = saved.guestName,
            notes = saved.notes,
            totalCost = saved.totalCost
        )
    }

    @Transactional(readOnly = true)
    fun getMyGuestMeals(userEmail: String): List<GuestMealDto> {
        val user = userRepository.findByEmail(userEmail)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "User not found") }

        val membership = membershipRepository.findByUserIdAndStatus(user.id, MembershipStatus.ACTIVE).orElse(null)
            ?: return emptyList()

        val activeCycle = diningCycleRepository.findFirstByMessIdAndStatus(membership.messId, CycleStatus.ACTIVE).orElse(null)
            ?: return emptyList()

        return guestMealRepository.findAllByCycleIdAndHostUserId(activeCycle.id, user.id).map {
            GuestMealDto(
                id = it.id,
                date = it.date,
                session = it.session,
                guestCount = it.guestCount,
                mealUnits = it.mealUnits,
                guestName = it.guestName,
                notes = it.notes,
                totalCost = it.totalCost
            )
        }
    }

    @Transactional(readOnly = true)
    fun getStudentMealStatuses(userEmail: String, startDate: LocalDate, endDate: LocalDate): List<DailyMealStatusDto> {
        val user = userRepository.findByEmail(userEmail)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "User not found") }

        val membership = membershipRepository.findByUserIdAndStatus(user.id, MembershipStatus.ACTIVE).orElse(null)
            ?: return emptyList()

        val messId = membership.messId
        val activeCycle = diningCycleRepository.findFirstByMessIdAndStatus(messId, CycleStatus.ACTIVE)
            .orElseGet {
                diningCycleRepository.findFirstByMessIdAndStatus(messId, CycleStatus.EXPIRING).orElse(null)
            }

        val cycleConfig = activeCycle?.let { cycleConfigRepository.findByCycleId(it.id).orElse(null) }
        val diningConfig = diningConfigRepository.findByMessId(messId).orElse(null)
        val pausedDays = if (activeCycle != null) cyclePausedDayRepository.findAllByCycleId(activeCycle.id) else emptyList()

        val cycleId = activeCycle?.id ?: ""
        val manualRowsInCycle = if (cycleId.isNotEmpty()) {
            dailyMealStatusRepository.findAllByUserIdAndCycleIdOrderByDateAsc(user.id, cycleId)
                .filter { !it.isAutoCarried }
        } else {
            emptyList()
        }

        val today = LocalDate.now(dhakaZone)
        val tomorrow = today.plusDays(1)
        val now = LocalTime.now(dhakaZone)

        val result = mutableListOf<DailyMealStatusDto>()
        var cursor = startDate
        while (!cursor.isAfter(endDate)) {
            val date = cursor
            cursor = cursor.plusDays(1)

            for (session in MealSession.entries) {
                val effective = effectiveMealService.getEffectiveMealStatus(
                    member = membership,
                    date = date,
                    session = session,
                    cycleConfig = cycleConfig,
                    diningConfig = diningConfig,
                    pausedDays = pausedDays,
                    manualRowsInCycle = manualRowsInCycle,
                    forCalculation = false
                )

                // Only include sessions that are enabled
                if (effective.reason != "Session $session is disabled") {
                    val cutoffStr = when (session) {
                        MealSession.BREAKFAST -> cycleConfig?.breakfastCutoff ?: "07:00"
                        MealSession.LUNCH -> cycleConfig?.lunchCutoff ?: "12:00"
                        MealSession.DINNER -> cycleConfig?.dinnerCutoff ?: "19:00"
                    }
                    val cutoff = parseCutoffTime(cutoffStr)
                    val isCutoffPassed = date.isBefore(today) || (date.isEqual(today) && !now.isBefore(cutoff))

                    val tomorrowRow = manualRowsInCycle.find { it.date == tomorrow && it.session == session }
                    val pendingState = if (date.isEqual(today) && tomorrowRow != null && tomorrowRow.status != effective.status) {
                        tomorrowRow.status
                    } else {
                        null
                    }

                    val rowOnDate = manualRowsInCycle.find { it.date == date && it.session == session }

                    result.add(
                        DailyMealStatusDto(
                            id = rowOnDate?.id ?: "sticky-${user.id}-$date-$session",
                            date = date,
                            session = session,
                            status = effective.status,
                            unitValue = effective.unitValue,
                            isAutoCarried = false,
                            currentStateToday = effective.status,
                            pendingState = pendingState,
                            effectiveFrom = date,
                            isLocked = isCutoffPassed,
                            cutoffTime = cutoffStr,
                            overriddenById = rowOnDate?.overriddenById,
                            overriddenAt = rowOnDate?.overriddenAt
                        )
                    )
                }
            }
        }
        return result
    }
}
