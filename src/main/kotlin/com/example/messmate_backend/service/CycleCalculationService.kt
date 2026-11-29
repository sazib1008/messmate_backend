package com.example.messmate_backend.service

import com.example.messmate_backend.dto.*
import com.example.messmate_backend.engine.*
import com.example.messmate_backend.entity.*
import com.example.messmate_backend.model.enums.*
import com.example.messmate_backend.repository.*
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

data class ActiveCycleDto(
    val id: String,
    val messId: String,
    val cycleNumber: Int,
    val startDate: LocalDate,
    val targetActiveDays: Int,
    val countedActiveDays: Int,
    val remainingActiveDays: Int,
    val scheduledEndDate: LocalDate,
    val status: CycleStatus,
    val isExpiringSoon: Boolean,
    val isCompleted: Boolean,
    val pausedDays: List<PausedDayDto>,
    val config: CycleConfigurationDto?,
    val messPhase: MessPhase = MessPhase.ACTIVE,
    val passiveStartDate: LocalDate = scheduledEndDate.plusDays(1)
)

data class PausedDayDto(
    val id: String,
    val date: LocalDate,
    val session: MealSession?,
    val reason: String
)

data class PauseDayRequest(
    val messId: String,
    val pausedDate: LocalDate,
    val session: MealSession? = null,
    val reason: String
)

data class PastCycleSummaryDto(
    val id: String,
    val cycleNumber: Int,
    val startDate: LocalDate,
    val endDate: LocalDate?,
    val targetActiveDays: Int,
    val totalExpenses: BigDecimal,
    val totalCountedUnits: BigDecimal,
    val mealRate: BigDecimal,
    val status: CycleStatus
)

@Service
class CycleCalculationService(
    private val diningCycleRepository: DiningCycleRepository,
    private val cyclePausedDayRepository: CyclePausedDayRepository,
    private val cycleConfigRepository: CycleConfigurationRepository,
    private val membershipRepository: MessMembershipRepository,
    private val dailyMealStatusRepository: DailyMealStatusRepository,
    private val guestMealRepository: GuestMealRepository,
    private val expenseRepository: ExpenseRepository,
    private val depositRepository: DepositRepository,
    private val mealCalculationRepository: MealCalculationRepository,
    private val studentCycleSummaryRepository: StudentCycleSummaryRepository,
    private val balanceLedgerRepository: BalanceLedgerRepository,
    private val userRepository: UserRepository,
    private val diningConfigRepository: DiningConfigurationRepository,
    private val notificationService: NotificationService,
    private val effectiveMealService: EffectiveMealService,
    private val messAuthService: MessAuthorizationService,
    private val messPhaseService: MessPhaseService
) {

    private val dhakaZone = ZoneId.of("Asia/Dhaka")

    @Transactional
    fun getActiveCycle(messId: String, callerEmail: String? = null): ActiveCycleDto {
        if (callerEmail != null) {
            messAuthService.requireActiveMemberInMess(messId, callerEmail)
        }

        val today = messPhaseService.todayDhaka()

        // Find current active or expiring cycle
        var cycle = diningCycleRepository.findFirstByMessIdAndStatus(messId, CycleStatus.ACTIVE)
            .orElseGet {
                diningCycleRepository.findFirstByMessIdAndStatus(messId, CycleStatus.EXPIRING)
                    .orElseGet {
                        diningCycleRepository.findFirstByMessIdAndStatus(messId, CycleStatus.FINALIZING)
                            .orElse(null)
                    }
            }

        // If no active cycle found, retrieve the latest cycle (which could be COMPLETED)
        if (cycle == null) {
            cycle = diningCycleRepository.findAllByMessIdOrderByCycleNumberDesc(messId).firstOrNull()
                ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "No dining cycle found for Meal $messId")
        }

        val pausedDays = cyclePausedDayRepository.findAllByCycleId(cycle.id)
        val pausedDates = pausedDays.filter { it.session == null }.map { it.pausedDate }.toSet()

        val timeline = CycleTimeline(
            startDate = cycle.startDate,
            targetActiveDays = cycle.targetActiveDays,
            pausedDates = pausedDates
        )

        val updatedScheduledEnd = timeline.calculateScheduledEndDate()
        val countedActiveDays = timeline.calculateCountedActiveDays(today)

        if (cycle.status != CycleStatus.COMPLETED && cycle.status != CycleStatus.CANCELLED) {
            var stateChanged = false
            if (cycle.scheduledEndDate != updatedScheduledEnd || cycle.countedActiveDays != countedActiveDays) {
                cycle.scheduledEndDate = updatedScheduledEnd
                cycle.countedActiveDays = countedActiveDays
                stateChanged = true
            }

            // Expiration detection: notify when remaining active days <= 3
            val remainingDays = maxOf(0, cycle.targetActiveDays - countedActiveDays)
            if (remainingDays <= 3 && remainingDays > 0 && cycle.status == CycleStatus.ACTIVE) {
                cycle.status = CycleStatus.EXPIRING
                stateChanged = true
            } else if (remainingDays == 0 && (cycle.status == CycleStatus.ACTIVE || cycle.status == CycleStatus.EXPIRING)) {
                cycle.status = CycleStatus.FINALIZING
                stateChanged = true
            }

            if (stateChanged) {
                diningCycleRepository.save(cycle)
            }
        }

        val remainingActiveDays = maxOf(0, cycle.targetActiveDays - cycle.countedActiveDays)
        val isExpiringSoon = remainingActiveDays in 1..3
        val isCompleted = cycle.status == CycleStatus.COMPLETED

        val configEntity = cycleConfigRepository.findByCycleId(cycle.id).orElse(null)
        val configDto = configEntity?.let { mapCycleConfigDto(it) }

        val messPhase = MessPhaseService.computeMessPhase(today, cycle.startDate, cycle.scheduledEndDate)
        return ActiveCycleDto(
            id = cycle.id,
            messId = cycle.messId,
            cycleNumber = cycle.cycleNumber,
            startDate = cycle.startDate,
            targetActiveDays = cycle.targetActiveDays,
            countedActiveDays = cycle.countedActiveDays,
            remainingActiveDays = remainingActiveDays,
            scheduledEndDate = cycle.scheduledEndDate,
            status = cycle.status,
            isExpiringSoon = isExpiringSoon,
            isCompleted = isCompleted,
            pausedDays = pausedDays.map {
                PausedDayDto(
                    id = it.id,
                    date = it.pausedDate,
                    session = it.session,
                    reason = it.reason
                )
            },
            config = configDto,
            messPhase = messPhase,
            passiveStartDate = cycle.scheduledEndDate.plusDays(1)
        )
    }

    @Transactional
    fun pauseDay(request: PauseDayRequest, callerEmail: String? = null): ActiveCycleDto {
        if (callerEmail != null) {
            val caller = userRepository.findByEmail(callerEmail)
                .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Caller not found") }
            val membership = membershipRepository.findByMessIdAndUserId(request.messId, caller.id)
                .orElseThrow { ResponseStatusException(HttpStatus.FORBIDDEN, "You do not belong to this Mess") }
            if (membership.status != MembershipStatus.ACTIVE || !membership.role.isOwnerOrManager) {
                throw ResponseStatusException(HttpStatus.FORBIDDEN, "Only active Mess Owner or Managers can pause dining days")
            }
        }

        val cycle = diningCycleRepository.findFirstByMessIdAndStatus(request.messId, CycleStatus.ACTIVE)
            .orElseGet {
                diningCycleRepository.findFirstByMessIdAndStatus(request.messId, CycleStatus.EXPIRING)
                    .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "No active cycle found") }
            }

        if (messPhaseService.getPhase(request.messId) != MessPhase.ACTIVE) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Holidays can only be declared while the mess is ACTIVE.")
        }

        val today = messPhaseService.todayDhaka()
        if (!request.pausedDate.isAfter(today)) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "A day-off must be declared by 23:59 of the previous day (Asia/Dhaka). Today ($today) and past dates cannot be paused."
            )
        }

        val allPausedDays = cyclePausedDayRepository.findAllByCycleId(cycle.id)
        val currentScheduledEnd = CycleTimeline(
            startDate = cycle.startDate,
            targetActiveDays = cycle.targetActiveDays,
            pausedDates = allPausedDays.filter { it.session == null }.map { it.pausedDate }.toSet()
        ).calculateScheduledEndDate()

        if (request.pausedDate.isBefore(cycle.startDate) || request.pausedDate.isAfter(currentScheduledEnd)) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Paused date (${request.pausedDate}) must fall within the active cycle (${cycle.startDate} to $currentScheduledEnd)."
            )
        }

        val existingPauses = cyclePausedDayRepository.findAllByCycleIdAndPausedDate(cycle.id, request.pausedDate)
        if (request.session == null) {
            if (existingPauses.any { it.session == null }) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Date ${request.pausedDate} is already paused for the whole day")
            }
        } else {
            if (existingPauses.any { it.session == null || it.session == request.session }) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Date ${request.pausedDate} is already paused for session ${request.session}")
            }
        }

        val pausedDay = CyclePausedDay(
            cycleId = cycle.id,
            pausedDate = request.pausedDate,
            session = request.session,
            reason = request.reason.trim()
        )
        cyclePausedDayRepository.save(pausedDay)

        return getActiveCycle(request.messId)
    }

    @Transactional
    fun calculateAndSave(
        messId: String,
        isFinal: Boolean = false,
        callerEmail: String? = null
    ): CycleCalculationResult {
        if (callerEmail != null) {
            if (isFinal) {
                messAuthService.requireActiveManagerInMess(messId, callerEmail, "finalize cycle settlement")
            } else {
                messAuthService.requireActiveMemberInMess(messId, callerEmail)
            }
        }

        // Fetch cycle (ACTIVE, EXPIRING, or FINALIZING)
        val cycle = diningCycleRepository.findFirstByMessIdAndStatus(messId, CycleStatus.ACTIVE)
            .orElseGet {
                diningCycleRepository.findFirstByMessIdAndStatus(messId, CycleStatus.EXPIRING)
                    .orElseGet {
                        diningCycleRepository.findFirstByMessIdAndStatus(messId, CycleStatus.FINALIZING)
                            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "No active or settling cycle found for Meal $messId") }
                    }
            }

        // Cycle Configuration Snapshot
        val cycleConfig = cycleConfigRepository.findByCycleId(cycle.id).orElse(null)
        val diningConfig = diningConfigRepository.findByMessId(messId).orElse(null)

        val pausedDays = cyclePausedDayRepository.findAllByCycleId(cycle.id)
        val timeline = CycleTimeline(
            startDate = cycle.startDate,
            targetActiveDays = cycle.targetActiveDays,
            pausedDates = pausedDays.filter { it.session == null }.map { it.pausedDate }.toSet()
        )

        // 1. Gather all dining memberships (all active members or members who left during this cycle)
        val memberships = membershipRepository.findAllByMessId(messId)
            .filter { it.role != UserRole.CHEF }
            .filter { it.status == MembershipStatus.ACTIVE || (it.leaveDate != null && !it.leaveDate!!.toLocalDate().isBefore(cycle.startDate)) }

        // 2. Gather expenses
        val expenses = expenseRepository.findAllByCycleIdOrderByExpenseDateDesc(cycle.id)
        val totalExpenses = expenses.fold(BigDecimal.ZERO) { acc, exp -> acc.add(exp.amount) }

        val today = messPhaseService.todayDhaka()

        // 3. Batch-load cycle meal logs, guest meals, approved deposits, and users (avoids N+1 queries)
        val distinctUserIds = memberships.map { it.userId }.distinct()
        val usersById = if (distinctUserIds.isEmpty()) emptyMap() else userRepository.findAllById(distinctUserIds).associateBy { it.id }
        val dailyMealsByUser = dailyMealStatusRepository.findAllByCycleId(cycle.id).groupBy { it.userId }
        val guestMealsByUser = guestMealRepository.findAllByCycleId(cycle.id).groupBy { it.hostUserId }
        val approvedDepositsByUser = depositRepository.findAllByCycleId(cycle.id)
            .filter { it.status == DepositStatus.APPROVED }
            .groupBy { it.userId }

        // Group by userId so returning members who rejoined are counted once in N while summing units across periods
        val memberInputs = memberships.groupBy { it.userId }.map { (userId, periods) ->
            val userMeals = dailyMealsByUser[userId].orEmpty()
            val earliestJoin = periods.minOf { it.joinDate.toLocalDate() }
            val effectiveLeave = if (periods.any { it.leaveDate == null }) null else periods.mapNotNull { it.leaveDate?.toLocalDate() }.maxOrNull()

            val memberUnits = periods.fold(BigDecimal.ZERO) { acc, m ->
                acc.add(
                    effectiveMealService.calculateMemberCycleMealUnits(
                        member = m,
                        cycle = cycle,
                        cycleConfig = cycleConfig,
                        diningConfig = diningConfig,
                        pausedDays = pausedDays,
                        manualRowsInCycle = userMeals,
                        asOfDate = today
                    )
                )
            }

            val guestMeals = guestMealsByUser[userId].orEmpty()
            val guestUnits = guestMeals.fold(BigDecimal.ZERO) { acc, gm -> acc.add(gm.mealUnits) }

            val deposits = approvedDepositsByUser[userId].orEmpty()
            val totalDeposits = deposits.fold(BigDecimal.ZERO) { acc, dep -> acc.add(dep.amount) }

            MemberMealInput(
                userId = userId,
                fullName = usersById[userId]?.fullName ?: "Student",
                joinDate = earliestJoin,
                leaveDate = effectiveLeave,
                memberMealUnits = memberUnits,
                guestMealUnits = guestUnits,
                totalDeposits = totalDeposits
            )
        }

        // 4. Run pure financial calculation engine
        val expenseInputs = expenses.map { exp ->
            ExpenseItemInput(
                id = exp.id,
                category = exp.category.canonicalCategory,
                amount = exp.amount,
                targetMemberId = exp.targetMemberId,
                participantIds = exp.participantIds
            )
        }

        val result = FinancialCalculationEngine.calculateSettlement(
            timeline = timeline,
            asOfDate = LocalDate.now(dhakaZone),
            members = memberInputs,
            expenses = expenseInputs,
            isFinal = isFinal
        )

        // 5. Persist or update MealCalculation record
        val existingCalc = mealCalculationRepository.findByCycleId(cycle.id)
        val calculationRecord = existingCalc.orElseGet {
            MealCalculation(cycleId = cycle.id, messId = messId)
        }
        calculationRecord.totalExpenses = result.totalExpenses
        calculationRecord.mealVariableExpenses = result.mealVariableExpenses
        calculationRecord.fixedOverheadExpenses = result.fixedOverheadExpenses
        calculationRecord.individualDirectExpenses = result.individualDirectExpenses
        calculationRecord.adHocSpecialExpenses = result.adHocSpecialExpenses
        calculationRecord.totalMemberUnits = result.totalMemberUnits
        calculationRecord.totalGuestUnits = result.totalGuestUnits
        calculationRecord.totalCountedUnits = result.totalCountedUnits
        calculationRecord.mealRate = result.mealRate
        calculationRecord.calculatedAt = LocalDateTime.now()
        calculationRecord.isFinal = isFinal
        mealCalculationRepository.save(calculationRecord)

        // 6. Batch persist StudentCycleSummary records
        val existingSummariesByUser = studentCycleSummaryRepository.findAllByCycleId(cycle.id).associateBy { it.userId }
        val nowTs = LocalDateTime.now()
        val summariesToSave = result.memberSummaries.map { summary ->
            val summaryRecord = existingSummariesByUser[summary.userId]
                ?: StudentCycleSummary(cycleId = cycle.id, userId = summary.userId)
            summaryRecord.activeDays = summary.activeDays
            summaryRecord.isProrated = summary.isProrated
            summaryRecord.proratedJoinDate = summary.proratedJoinDate
            summaryRecord.proratedLeaveDate = summary.proratedLeaveDate
            summaryRecord.totalMemberUnits = summary.totalMemberUnits
            summaryRecord.totalGuestUnits = summary.totalGuestUnits
            summaryRecord.totalMealCost = summary.mealCost
            summaryRecord.totalGuestCost = summary.guestCost
            summaryRecord.fixedOverheadCost = summary.fixedOverheadCost
            summaryRecord.individualDirectCost = summary.individualDirectCost
            summaryRecord.adHocSpecialCost = summary.adHocSpecialCost
            summaryRecord.totalDeposits = summary.totalDeposits
            summaryRecord.netBalance = summary.netBalance
            summaryRecord.hasNegativeBalance = summary.hasNegativeBalance
            summaryRecord.updatedAt = nowTs
            summaryRecord
        }
        studentCycleSummaryRepository.saveAll(summariesToSave)

        // 7. Batch update guest meals rate
        val memberUserIdSet = distinctUserIds.toSet()
        val guestMealsToUpdate = guestMealsByUser
            .filterKeys { it in memberUserIdSet }
            .values
            .flatten()
            .onEach { gm ->
                if (isFinal) {
                    gm.finalRate = result.mealRate
                } else {
                    gm.provisionalRate = result.mealRate
                }
                gm.totalCost = gm.mealUnits.multiply(result.mealRate)
            }
        if (guestMealsToUpdate.isNotEmpty()) {
            guestMealRepository.saveAll(guestMealsToUpdate)
        }

        // 8. If finalizing: close cycle, write immutable balance ledger entries and post-cycle settlement entries
        if (isFinal) {
            cycle.status = CycleStatus.COMPLETED
            cycle.actualEndDate = today
            diningCycleRepository.save(cycle)

            val ledgersToSave = mutableListOf<BalanceLedger>()
            result.memberSummaries.forEach { summary ->
                // Final settlement meal charge
                ledgersToSave.add(
                    BalanceLedger(
                        messId = messId,
                        userId = summary.userId,
                        cycleId = cycle.id,
                        entryType = LedgerEntryType.MEAL_CHARGE,
                        amount = -(summary.totalCost),
                        balanceAfter = summary.netBalance,
                        referenceId = calculationRecord.id,
                        description = "Cycle #${cycle.cycleNumber} Final Settlement (${summary.totalMemberUnits + summary.totalGuestUnits} units @ ${result.mealRate} BDT)"
                    )
                )

                // Post-cycle settlement entries (no balance carry-forward; handled offline)
                if (summary.netBalance > BigDecimal.ZERO) {
                    ledgersToSave.add(
                        BalanceLedger(
                            messId = messId,
                            userId = summary.userId,
                            cycleId = cycle.id,
                            entryType = LedgerEntryType.REFUND_DUE,
                            amount = summary.netBalance,
                            balanceAfter = summary.netBalance,
                            status = "PENDING",
                            referenceId = "REFUND-C${cycle.cycleNumber}",
                            description = "Cycle #${cycle.cycleNumber} surplus refund due: ৳${summary.netBalance}"
                        )
                    )
                } else if (summary.netBalance < BigDecimal.ZERO) {
                    ledgersToSave.add(
                        BalanceLedger(
                            messId = messId,
                            userId = summary.userId,
                            cycleId = cycle.id,
                            entryType = LedgerEntryType.DUES,
                            amount = summary.netBalance.abs(),
                            balanceAfter = summary.netBalance,
                            status = "PENDING",
                            referenceId = "DUES-C${cycle.cycleNumber}",
                            description = "Cycle #${cycle.cycleNumber} outstanding dues: ৳${summary.netBalance.abs()}"
                        )
                    )
                }
            }
            if (ledgersToSave.isNotEmpty()) {
                balanceLedgerRepository.saveAll(ledgersToSave)
            }

            try {
                val memberUserIds = membershipRepository.findAllByMessIdAndStatus(messId, MembershipStatus.ACTIVE)
                    .map { it.userId }
                if (memberUserIds.isNotEmpty()) {
                    notificationService.sendPushToUsers(
                        userIds = memberUserIds,
                        title = "Cycle #${cycle.cycleNumber} Concluded",
                        body = "Final settlement completed. Meal rate: ৳${result.mealRate}/unit. View your balance ledger.",
                        data = mapOf(
                            "screen" to "wallet",
                            "type" to "CYCLE_CONCLUDED",
                            "messId" to messId,
                            "cycleNumber" to cycle.cycleNumber.toString()
                        )
                    )
                }
            } catch (e: Exception) {
                // Guard: notification failure must never block cycle completion
            }
        }

        return result
    }

    @Transactional
    fun startNewCycle(messId: String, request: StartNewCycleRequest, callerEmail: String): ActiveCycleDto {
        val caller = userRepository.findByEmail(callerEmail)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Caller not found") }

        val membership = membershipRepository.findByMessIdAndUserId(messId, caller.id)
            .orElseThrow { ResponseStatusException(HttpStatus.FORBIDDEN, "You do not belong to this Meal") }

        if (membership.status != MembershipStatus.ACTIVE || !membership.role.isOwnerOrManager) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Only active Meal Owner or Managers can start a new cycle")
        }

        // Check if there is an active cycle
        val existingActive = diningCycleRepository.findFirstByMessIdAndStatus(messId, CycleStatus.ACTIVE)
        if (existingActive.isPresent) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Cycle #${existingActive.get().cycleNumber} is still ACTIVE. Please finalize it before starting a new cycle."
            )
        }

        // Get max cycle number
        val allCycles = diningCycleRepository.findAllByMessIdOrderByCycleNumberDesc(messId)
        val nextCycleNumber = (allCycles.firstOrNull()?.cycleNumber ?: 0) + 1

        if (request.targetActiveDays < 1 || request.targetActiveDays > 365) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Target active days must be between 1 and 365 days")
        }

        val today = messPhaseService.todayDhaka()
        val targetDays = request.targetActiveDays

        val newCycle = DiningCycle(
            messId = messId,
            cycleNumber = nextCycleNumber,
            startDate = today,
            targetActiveDays = targetDays,
            countedActiveDays = 0,
            scheduledEndDate = today.plusDays(targetDays.toLong()),
            status = CycleStatus.ACTIVE,
            notes = request.notes
        )
        val savedCycle = diningCycleRepository.save(newCycle)

        // Snapshot new configuration for this cycle (defaultCarryForward is deprecated/false)
        val cycleConfig = CycleConfiguration(
            cycleId = savedCycle.id,
            messId = messId,
            currency = "BDT",
            defaultCarryForward = false,
            breakfastEnabled = request.breakfastEnabled,
            lunchEnabled = request.lunchEnabled,
            dinnerEnabled = request.dinnerEnabled,
            breakfastCutoff = request.breakfastCutoff,
            lunchCutoff = request.lunchCutoff,
            dinnerCutoff = request.dinnerCutoff,
            breakfastMultiplier = request.breakfastMultiplier,
            lunchMultiplier = request.lunchMultiplier,
            dinnerMultiplier = request.dinnerMultiplier,
            combinedSessionRule = request.combinedSessionRule,
            targetActiveDays = targetDays
        )
        cycleConfigRepository.save(cycleConfig)

        try {
            val memberUserIds = membershipRepository.findAllByMessIdAndStatus(messId, MembershipStatus.ACTIVE)
                .map { it.userId }
            if (memberUserIds.isNotEmpty()) {
                notificationService.sendPushToUsers(
                    userIds = memberUserIds,
                    title = "New Billing Cycle Started",
                    body = "Cycle #${savedCycle.cycleNumber} has started.",
                    data = mapOf(
                        "screen" to "wallet",
                        "type" to "NEW_CYCLE_STARTED",
                        "messId" to messId,
                        "cycleNumber" to savedCycle.cycleNumber.toString()
                    )
                )
            }
        } catch (e: Exception) {
            // Guard: notification failure must never block cycle creation
        }

        return getActiveCycle(messId)
    }

    @Transactional(readOnly = true)
    fun getCycleHistory(messId: String, callerEmail: String? = null): List<PastCycleSummaryDto> {
        if (callerEmail != null) {
            messAuthService.requireActiveMemberInMess(messId, callerEmail)
        }

        val cycles = diningCycleRepository.findAllByMessIdOrderByCycleNumberDesc(messId)
        val calculationsByCycleId = mealCalculationRepository.findAllByMessId(messId).associateBy { it.cycleId }
        return cycles.map { cycle ->
            val calc = calculationsByCycleId[cycle.id]
            PastCycleSummaryDto(
                id = cycle.id,
                cycleNumber = cycle.cycleNumber,
                startDate = cycle.startDate,
                endDate = cycle.actualEndDate ?: cycle.scheduledEndDate,
                targetActiveDays = cycle.targetActiveDays,
                totalExpenses = calc?.totalExpenses ?: BigDecimal.ZERO,
                totalCountedUnits = calc?.totalCountedUnits ?: BigDecimal.ZERO,
                mealRate = calc?.mealRate ?: BigDecimal.ZERO,
                status = cycle.status
            )
        }
    }

    @Transactional
    fun settleRefund(ledgerId: String, callerEmail: String): LedgerSettlementDto {
        val caller = userRepository.findByEmail(callerEmail)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Caller not found") }

        val ledger = balanceLedgerRepository.findById(ledgerId)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Ledger entry not found") }

        val membership = membershipRepository.findByMessIdAndUserId(ledger.messId, caller.id)
            .orElseThrow { ResponseStatusException(HttpStatus.FORBIDDEN, "You do not belong to this Mess") }

        if (membership.status != MembershipStatus.ACTIVE || !membership.role.isOwnerOrManager) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Only active Mess Owner or Managers can settle refunds")
        }

        if (ledger.status == "SETTLED") {
            throw ResponseStatusException(HttpStatus.CONFLICT, "Ledger entry has already been settled")
        }

        if (ledger.entryType != LedgerEntryType.REFUND_DUE) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Ledger entry is not a REFUND_DUE")
        }

        ledger.status = "SETTLED"
        ledger.settledById = caller.id
        ledger.settledAt = LocalDateTime.now()
        val saved = balanceLedgerRepository.save(ledger)

        val targetUser = userRepository.findById(ledger.userId).orElse(null)
        return LedgerSettlementDto(
            id = saved.id,
            userId = saved.userId,
            userFullName = targetUser?.fullName ?: "Member",
            userEmail = targetUser?.email ?: "",
            cycleId = saved.cycleId,
            entryType = saved.entryType,
            amount = saved.amount,
            status = saved.status,
            description = saved.description,
            settledById = saved.settledById,
            settledAt = saved.settledAt,
            createdAt = saved.createdAt
        )
    }

    @Transactional
    fun collectDue(ledgerId: String, callerEmail: String): LedgerSettlementDto {
        val caller = userRepository.findByEmail(callerEmail)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Caller not found") }

        val ledger = balanceLedgerRepository.findById(ledgerId)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Ledger entry not found") }

        val membership = membershipRepository.findByMessIdAndUserId(ledger.messId, caller.id)
            .orElseThrow { ResponseStatusException(HttpStatus.FORBIDDEN, "You do not belong to this Mess") }

        if (membership.status != MembershipStatus.ACTIVE || !membership.role.isOwnerOrManager) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Only active Mess Owner or Managers can collect dues")
        }

        if (ledger.status == "SETTLED") {
            throw ResponseStatusException(HttpStatus.CONFLICT, "Ledger entry has already been collected/settled")
        }

        if (ledger.entryType != LedgerEntryType.DUES) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Ledger entry is not DUES")
        }

        ledger.status = "SETTLED"
        ledger.settledById = caller.id
        ledger.settledAt = LocalDateTime.now()
        val saved = balanceLedgerRepository.save(ledger)

        val targetUser = userRepository.findById(ledger.userId).orElse(null)
        return LedgerSettlementDto(
            id = saved.id,
            userId = saved.userId,
            userFullName = targetUser?.fullName ?: "Member",
            userEmail = targetUser?.email ?: "",
            cycleId = saved.cycleId,
            entryType = saved.entryType,
            amount = saved.amount,
            status = saved.status,
            description = saved.description,
            settledById = saved.settledById,
            settledAt = saved.settledAt,
            createdAt = saved.createdAt
        )
    }

    @Transactional(readOnly = true)
    fun getPendingSettlements(messId: String, callerEmail: String): List<LedgerSettlementDto> {
        messAuthService.requireActiveManagerInMess(messId, callerEmail, "view settlement ledger")

        val entries = balanceLedgerRepository.findAllByMessIdAndStatusOrderByCreatedAtDesc(messId, "PENDING")
            .filter { it.entryType == LedgerEntryType.REFUND_DUE || it.entryType == LedgerEntryType.DUES }

        val userIds = entries.map { it.userId }.toSet()
        val usersMap = userRepository.findAllById(userIds).associateBy { it.id }

        return entries.map {
            val u = usersMap[it.userId]
            LedgerSettlementDto(
                id = it.id,
                userId = it.userId,
                userFullName = u?.fullName ?: "Member",
                userEmail = u?.email ?: "",
                cycleId = it.cycleId,
                entryType = it.entryType,
                amount = it.amount,
                status = it.status,
                description = it.description,
                settledById = it.settledById,
                settledAt = it.settledAt,
                createdAt = it.createdAt
            )
        }
    }

    private fun mapCycleConfigDto(cfg: CycleConfiguration): CycleConfigurationDto {
        return CycleConfigurationDto(
            id = cfg.id,
            cycleId = cfg.cycleId,
            mealId = cfg.messId,
            currency = cfg.currency,
            breakfastEnabled = cfg.breakfastEnabled,
            lunchEnabled = cfg.lunchEnabled,
            dinnerEnabled = cfg.dinnerEnabled,
            breakfastCutoff = cfg.breakfastCutoff,
            lunchCutoff = cfg.lunchCutoff,
            dinnerCutoff = cfg.dinnerCutoff,
            breakfastMultiplier = cfg.breakfastMultiplier,
            lunchMultiplier = cfg.lunchMultiplier,
            dinnerMultiplier = cfg.dinnerMultiplier,
            combinedSessionRule = cfg.combinedSessionRule,
            targetActiveDays = cfg.targetActiveDays
        )
    }
}
