package com.example.messmate_backend.model.enums

enum class UserRole {
    OWNER,
    MANAGER,
    MEMBER,
    CHEF,
    PRIMARY_MANAGER,
    STUDENT;

    val isOwnerOrManager: Boolean
        get() = this == OWNER || this == PRIMARY_MANAGER || this == MANAGER

    val isOwner: Boolean
        get() = this == OWNER || this == PRIMARY_MANAGER

    val canonicalRole: UserRole
        get() = when (this) {
            PRIMARY_MANAGER -> OWNER
            STUDENT -> MEMBER
            else -> this
        }
}

enum class JoinRequestStatus {
    PENDING,
    APPROVED,
    REJECTED
}

enum class MembershipStatus {
    ACTIVE,
    INACTIVE,
    SUSPENDED,
    LEFT
}

enum class MealSession {
    BREAKFAST,
    LUNCH,
    DINNER
}

enum class MealStatus {
    ON,
    OFF
}

enum class CycleStatus {
    ACTIVE,
    EXPIRING,
    FINALIZING,
    COMPLETED,
    CANCELLED
}

enum class ExpenseCategory {
    MEAL_VARIABLE,
    FIXED_OVERHEAD,
    INDIVIDUAL_DIRECT,
    AD_HOC_SPECIAL,

    // Legacy aliases mapped to the 4 canonical tiers:
    GROCERY,
    VEGETABLE,
    GAS,
    MEAT_FISH,
    UTILITY,
    CHEF_SALARY,
    SPICE,
    OTHER;

    val canonicalCategory: ExpenseCategory
        get() = when (this) {
            MEAL_VARIABLE, GROCERY, VEGETABLE, MEAT_FISH, SPICE -> MEAL_VARIABLE
            FIXED_OVERHEAD, GAS, UTILITY, CHEF_SALARY -> FIXED_OVERHEAD
            INDIVIDUAL_DIRECT -> INDIVIDUAL_DIRECT
            AD_HOC_SPECIAL, OTHER -> AD_HOC_SPECIAL
        }

    companion object {
        @JvmStatic
        @com.fasterxml.jackson.annotation.JsonCreator
        fun fromString(value: String?): ExpenseCategory {
            if (value.isNullOrBlank()) {
                throw IllegalArgumentException("Expense category cannot be blank")
            }
            val normalized = value.trim().uppercase().replace(" ", "_").replace("-", "_")
            return entries.firstOrNull { it.name == normalized }
                ?: throw IllegalArgumentException("Unknown expense category: $value")
        }
    }
}

enum class PaymentMethod {
    CASH,
    BKASH,
    NAGAD,
    BANK_TRANSFER,
    OTHER
}

enum class DepositStatus {
    PENDING,
    APPROVED,
    REJECTED
}

enum class LedgerEntryType {
    DEPOSIT,
    MEAL_CHARGE,
    GUEST_MEAL_CHARGE,
    ADJUSTMENT,
    REFUND,
    REFUND_DUE,
    DUES,
    @Deprecated("Surplus funds must never be forfeited; settled via REFUND_DUE offline.")
    SURPLUS_FORFEITED
}

enum class VoteStatus {
    PENDING,
    PASSED,
    REJECTED,
    EXPIRED
}

enum class VoteDecision {
    APPROVE,
    REJECT
}

enum class MessPhase {
    SETUP,
    ACTIVE,
    PASSIVE
}
