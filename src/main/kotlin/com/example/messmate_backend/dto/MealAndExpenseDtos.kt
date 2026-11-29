package com.example.messmate_backend.dto

import com.example.messmate_backend.model.enums.ExpenseCategory
import com.example.messmate_backend.model.enums.LedgerEntryType
import com.example.messmate_backend.model.enums.MealSession
import com.example.messmate_backend.model.enums.MealStatus
import com.fasterxml.jackson.annotation.JsonProperty
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime

data class ToggleMealRequest(
    val session: MealSession,
    val status: MealStatus,
    val date: LocalDate? = null
)

data class StickyMealToggleResponse(
    val session: MealSession,
    val currentStateToday: MealStatus,
    val pendingState: MealStatus? = null,
    val effectiveFrom: LocalDate,
    val cutoffTime: String,
    val isCutoffPassed: Boolean,
    val unitValue: BigDecimal,
    val message: String
)

data class DailyMealStatusDto(
    val id: String,
    val date: LocalDate,
    val session: MealSession,
    val status: MealStatus,
    val unitValue: BigDecimal,
    val isAutoCarried: Boolean,
    val currentStateToday: MealStatus = status,
    val pendingState: MealStatus? = null,
    val effectiveFrom: LocalDate = date,
    val isLocked: Boolean = false,
    val cutoffTime: String? = null,
    val message: String? = null
)

data class LedgerSettlementDto(
    val id: String,
    val userId: String,
    val userFullName: String,
    val userEmail: String,
    val cycleId: String?,
    val entryType: LedgerEntryType,
    val amount: BigDecimal,
    val status: String,
    val description: String,
    val settledById: String?,
    val settledAt: LocalDateTime?,
    val createdAt: LocalDateTime
)

data class BookGuestMealRequest(
    val date: LocalDate,
    val session: MealSession,
    val guestCount: Int,
    val guestName: String? = null,
    val notes: String? = null
)

data class CreateExpenseRequest(
    val category: ExpenseCategory,
    val title: String,
    val amount: BigDecimal,
    val expenseDate: LocalDate,
    val receiptUrl: String? = null,
    val notes: String? = null,
    val targetMemberId: String? = null,
    val participantIds: List<String>? = emptyList(),
    val correctsExpenseId: String? = null,
    val reason: String? = null
)

data class ExpenseDto(
    val id: String,
    val category: ExpenseCategory,
    val title: String,
    val amount: BigDecimal,
    val expenseDate: LocalDate,
    val receiptUrl: String?,
    val recordedByName: String,
    val notes: String?,
    val targetMemberId: String? = null,
    val targetMemberName: String? = null,
    val participantIds: List<String> = emptyList(),
    val correctsExpenseId: String? = null,
    val correctedExpenseTitle: String? = null,
    @get:JsonProperty("isCorrection")
    @param:JsonProperty("isCorrection")
    val isCorrection: Boolean = false,
    val reason: String? = null
)

data class SessionConfigDto(
    val session: MealSession,
    val unitValue: BigDecimal,
    val cutoffTime: String,
    @get:JsonProperty("isEnabled")
    @param:JsonProperty("isEnabled")
    val isEnabled: Boolean,
    val servingStartTime: String? = null,
    val servingEndTime: String? = null
)

data class DiningConfigDto(
    val defaultBreakfastOn: Boolean,
    val defaultLunchOn: Boolean,
    val defaultDinnerOn: Boolean,
    val currency: String,
    val sessions: List<SessionConfigDto>
)

data class MenuItemDto(
    val id: String,
    val dayOfWeek: Int,
    val session: MealSession,
    val itemName: String,
    val description: String?,
    val category: String?,
    val dietaryTags: List<String>
)

data class WeeklyMenuDto(
    val id: String,
    val title: String,
    val effectiveFrom: LocalDate,
    val items: List<MenuItemDto>,
    val activeSessions: List<MealSession> = emptyList()
)
