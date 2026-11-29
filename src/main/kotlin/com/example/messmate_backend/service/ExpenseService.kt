package com.example.messmate_backend.service

import com.example.messmate_backend.dto.CreateExpenseRequest
import com.example.messmate_backend.dto.ExpenseDto
import com.example.messmate_backend.entity.Expense
import com.example.messmate_backend.model.enums.*
import com.example.messmate_backend.model.enums.ExpenseCategory
import com.example.messmate_backend.model.enums.MembershipStatus
import com.example.messmate_backend.repository.*
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

@Service
class ExpenseService(
    private val expenseRepository: ExpenseRepository,
    private val diningCycleRepository: DiningCycleRepository,
    private val membershipRepository: MessMembershipRepository,
    private val userRepository: UserRepository,
    private val messAuthService: MessAuthorizationService,
    private val messPhaseService: MessPhaseService
) {

    private val dhakaZone = ZoneId.of("Asia/Dhaka")

    /**
     * Throws HTTP 409 Conflict if the expense's parent cycle has status COMPLETED (settled).
     * Once a cycle is concluded, all its expenses are frozen and immutable.
     */
    private fun assertCycleNotCompleted(cycleId: String) {
        val cycle = diningCycleRepository.findById(cycleId).orElse(null)
        if (cycle != null && cycle.status == CycleStatus.COMPLETED) {
            throw ResponseStatusException(
                HttpStatus.CONFLICT,
                "Cannot modify an expense from a settled cycle"
            )
        }
    }

    @Transactional
    fun createExpense(userEmail: String, request: CreateExpenseRequest): ExpenseDto {
        val user = userRepository.findByEmail(userEmail)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "User not found") }

        val membership = membershipRepository.findByUserIdAndStatus(user.id, MembershipStatus.ACTIVE)
            .orElseThrow { ResponseStatusException(HttpStatus.FORBIDDEN, "No active Meal membership found") }

        if (!membership.role.isOwnerOrManager) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Only Meal Owner or Managers can record expenses")
        }

        val messId = membership.messId
        val phase = messPhaseService.getPhase(messId)
        if (phase != MessPhase.ACTIVE) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Expenses can only be recorded while the mess is ACTIVE (current phase: $phase)."
            )
        }
        val cycle = diningCycleRepository.findFirstByMessIdAndStatus(messId, CycleStatus.ACTIVE)
            .orElseGet {
                diningCycleRepository.findFirstByMessIdAndStatus(messId, CycleStatus.EXPIRING)
                    .orElseThrow { ResponseStatusException(HttpStatus.BAD_REQUEST, "No active dining cycle found for Meal") }
            }

        val correctsId = request.correctsExpenseId?.trim()?.takeIf { it.isNotEmpty() }

        val finalCategory: ExpenseCategory
        val finalTitle: String
        val finalNotes: String?
        val correctedExpense: Expense?

        if (correctsId != null) {
            // 1. Amount must be strictly negative
            if (request.amount >= java.math.BigDecimal.ZERO) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Correction amount must be negative")
            }

            // 2. Requires a reason
            val reason = request.reason?.trim()?.takeIf { it.isNotEmpty() }
                ?: request.notes?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Correction requires a reason")

            // 3. Must reference an existing expense
            correctedExpense = expenseRepository.findById(correctsId)
                .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Referenced expense to correct was not found") }

            // 4. Must reference an expense in the same mess and active cycle
            if (correctedExpense.messId != messId || correctedExpense.cycleId != cycle.id) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Correction must reference an expense in the same mess and active cycle")
            }

            // 5. Cannot correct a correction entry
            if (correctedExpense.correctsExpenseId != null) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot correct a correction entry")
            }

            // 6. Sum of all corrections for one expense may not exceed original amount
            val existingCorrections = expenseRepository.findAllByCorrectsExpenseId(correctedExpense.id)
            val existingCorrectionTotal = existingCorrections.fold(java.math.BigDecimal.ZERO) { acc, c -> acc.add(c.amount.abs()) }
            val newCorrectionAbs = request.amount.abs()
            if (existingCorrectionTotal.add(newCorrectionAbs) > correctedExpense.amount) {
                throw ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Total corrections (${existingCorrectionTotal.add(newCorrectionAbs)}) cannot exceed original expense amount (${correctedExpense.amount})"
                )
            }

            finalCategory = correctedExpense.category
            finalTitle = request.title.trim().ifEmpty { "Correction: ${correctedExpense.title}" }
            finalNotes = reason
        } else {
            // 1. Category check: Only MEAL_VARIABLE and FIXED_OVERHEAD can be created
            if (request.category != ExpenseCategory.MEAL_VARIABLE && request.category != ExpenseCategory.FIXED_OVERHEAD) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Only MEAL_VARIABLE and FIXED_OVERHEAD expense categories can be created")
            }

            // 2. Normal expense amount must be greater than zero
            if (request.amount <= java.math.BigDecimal.ZERO) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expense amount must be greater than zero")
            }

            validateExpenseInput(request.title, request.amount, request.expenseDate)
            validateMessMembers(messId, request.targetMemberId, request.participantIds)

            finalCategory = request.category.canonicalCategory
            finalTitle = request.title.trim()
            finalNotes = request.notes
            correctedExpense = null
        }

        val isCorrection = correctsId != null
        val expense = Expense(
            cycleId = cycle.id,
            messId = messId,
            recordedById = user.id,
            category = finalCategory,
            title = finalTitle,
            amount = request.amount,
            expenseDate = request.expenseDate,
            receiptUrl = request.receiptUrl,
            notes = finalNotes,
            targetMemberId = if (isCorrection) null else request.targetMemberId?.takeIf { it.isNotBlank() },
            correctsExpenseId = correctedExpense?.id
        ).apply {
            if (!isCorrection) {
                this.participantIds = request.participantIds ?: emptyList()
            }
        }
        val saved = expenseRepository.save(expense)

        val targetMemberName = saved.targetMemberId?.let { targetId ->
            userRepository.findById(targetId).map { it.fullName }.orElse(null)
        }

        return ExpenseDto(
            id = saved.id,
            category = saved.category.canonicalCategory,
            title = saved.title,
            amount = saved.amount,
            expenseDate = saved.expenseDate,
            receiptUrl = saved.receiptUrl,
            recordedByName = user.fullName,
            notes = saved.notes,
            targetMemberId = saved.targetMemberId,
            targetMemberName = targetMemberName,
            participantIds = saved.participantIds,
            correctsExpenseId = saved.correctsExpenseId,
            correctedExpenseTitle = correctedExpense?.title,
            isCorrection = saved.correctsExpenseId != null,
            reason = if (saved.correctsExpenseId != null) saved.notes else null
        )
    }

    @Transactional(readOnly = true)
    fun listExpenses(messId: String, callerEmail: String? = null): List<ExpenseDto> {
        if (callerEmail != null) {
            messAuthService.requireActiveMemberInMess(messId, callerEmail)
        }

        val expenses = expenseRepository.findAllByMessIdOrderByExpenseDateDesc(messId)
        val expensesById = expenses.associateBy { it.id }
        val userIds = expenses.flatMap { listOfNotNull(it.recordedById, it.targetMemberId) }.toSet()
        val usersById = if (userIds.isEmpty()) emptyMap() else userRepository.findAllById(userIds).associateBy { it.id }

        return expenses.map {
            val correctedTitle = it.correctsExpenseId?.let { cId -> expensesById[cId]?.title }
            ExpenseDto(
                id = it.id,
                category = it.category.canonicalCategory,
                title = it.title,
                amount = it.amount,
                expenseDate = it.expenseDate,
                receiptUrl = it.receiptUrl,
                recordedByName = usersById[it.recordedById]?.fullName ?: "Manager",
                notes = it.notes,
                targetMemberId = it.targetMemberId,
                targetMemberName = it.targetMemberId?.let { tId -> usersById[tId]?.fullName },
                participantIds = it.participantIds,
                correctsExpenseId = it.correctsExpenseId,
                correctedExpenseTitle = correctedTitle,
                isCorrection = it.correctsExpenseId != null,
                reason = if (it.correctsExpenseId != null) it.notes else null
            )
        }
    }

    private fun validateExpenseInput(title: String, amount: java.math.BigDecimal, expenseDate: LocalDate? = null) {
        val trimmed = title.trim()
        if (trimmed.length < 3) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expense title must be at least 3 characters long")
        }
        if (trimmed.length > 120) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expense title cannot exceed 120 characters")
        }
        if (!trimmed.any { it.isLetter() }) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expense title must contain letters describing the item")
        }
        if (trimmed.all { it == trimmed[0] }) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expense title cannot consist of repetitive keys")
        }
        if (amount <= java.math.BigDecimal.ZERO) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expense amount must be greater than zero")
        }
        if (amount > java.math.BigDecimal("10000000")) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expense amount exceeds maximum allowable ceiling of ৳10,000,000")
        }
        if (expenseDate != null && expenseDate.isAfter(LocalDate.now(dhakaZone))) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expense date cannot be in the future")
        }
    }

    private fun validateMessMembers(messId: String, targetMemberId: String?, participantIds: List<String>?) {
        if (targetMemberId.isNullOrBlank() && participantIds.isNullOrEmpty()) return
        val memberUserIds = membershipRepository.findAllByMessId(messId).map { it.userId }.toSet()
        if (!targetMemberId.isNullOrBlank() && !memberUserIds.contains(targetMemberId)) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Target member $targetMemberId does not belong to this Mess")
        }
        if (!participantIds.isNullOrEmpty()) {
            for (pId in participantIds) {
                if (!memberUserIds.contains(pId)) {
                    throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Participant $pId does not belong to this Mess")
                }
            }
        }
    }
}
