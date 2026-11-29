package com.example.messmate_backend.engine

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

class FinancialCalculationEngineTest {

    private val startDate = LocalDate.of(2026, 8, 1)

    @Test
    fun `test normal 30-day cycle without paused days ends on day 30`() {
        val timeline = CycleTimeline(startDate = startDate, targetActiveDays = 30)

        val scheduledEnd = timeline.calculateScheduledEndDate()
        // 2026-08-01 + 29 days = 2026-08-30 (inclusive: 30 days)
        assertEquals(LocalDate.of(2026, 8, 30), scheduledEnd)

        val countedDays = timeline.calculateCountedActiveDays(asOfDate = LocalDate.of(2026, 8, 15))
        assertEquals(15, countedDays)
    }

    @Test
    fun `test cycle auto-extension when days are paused`() {
        // Pause 3 days: Aug 5, Aug 10, Aug 15
        val paused = setOf(
            LocalDate.of(2026, 8, 5),
            LocalDate.of(2026, 8, 10),
            LocalDate.of(2026, 8, 15)
        )
        val timeline = CycleTimeline(startDate = startDate, targetActiveDays = 30, pausedDates = paused)

        val scheduledEnd = timeline.calculateScheduledEndDate()
        // Standard 30 days ends Aug 30. With 3 paused days, it must end on Sep 2!
        assertEquals(LocalDate.of(2026, 9, 2), scheduledEnd)

        // Counted active days up to Aug 15: 15 calendar days minus 3 paused = 12 active days
        val countedDays = timeline.calculateCountedActiveDays(asOfDate = LocalDate.of(2026, 8, 15))
        assertEquals(12, countedDays)
    }

    @Test
    fun `test deterministic meal rate and normal cycle settlement`() {
        val timeline = CycleTimeline(startDate = startDate, targetActiveDays = 30)

        // 3 students:
        // Student A: 60 units, 4000 deposit
        // Student B: 50 units, 3500 deposit
        // Student C: 40 units, 3000 deposit
        // Total units = 150
        // Total expenses = 12,000 BDT
        // Expected Meal Rate = 12,000 / 150 = 80.0000 BDT
        val members = listOf(
            MemberMealInput("1", "Alice", startDate, null, BigDecimal("60.0"), BigDecimal.ZERO, BigDecimal("4000.0")),
            MemberMealInput("2", "Bob", startDate, null, BigDecimal("50.0"), BigDecimal.ZERO, BigDecimal("3500.0")),
            MemberMealInput("3", "Charlie", startDate, null, BigDecimal("40.0"), BigDecimal.ZERO, BigDecimal("3000.0"))
        )

        val result = FinancialCalculationEngine.calculateSettlement(
            timeline = timeline,
            asOfDate = LocalDate.of(2026, 8, 30),
            members = members,
            expensesTotal = BigDecimal("12000.00"),
            isFinal = true
        )

        assertEquals(BigDecimal("12000.00"), result.totalExpenses)
        assertEquals(BigDecimal("150.00"), result.totalCountedUnits)
        assertEquals(BigDecimal("80.0000"), result.mealRate)

        // Alice: 60 * 80 = 4800 cost, deposit 4000 -> net -800 (Negative!)
        val alice = result.memberSummaries.first { it.userId == "1" }
        assertEquals(BigDecimal("4800.00"), alice.mealCost)
        assertEquals(BigDecimal("-800.00"), alice.netBalance)
        assertTrue(alice.hasNegativeBalance)

        // Bob: 50 * 80 = 4000 cost, deposit 3500 -> net -500 (Negative!)
        val bob = result.memberSummaries.first { it.userId == "2" }
        assertEquals(BigDecimal("4000.00"), bob.mealCost)
        assertEquals(BigDecimal("-500.00"), bob.netBalance)
        assertTrue(bob.hasNegativeBalance)

        // Charlie: 40 * 80 = 3200 cost, deposit 3000 -> net -200 (Negative!)
        val charlie = result.memberSummaries.first { it.userId == "3" }
        assertEquals(BigDecimal("3200.00"), charlie.mealCost)
        assertEquals(BigDecimal("-200.00"), charlie.netBalance)
        assertTrue(charlie.hasNegativeBalance)
    }

    @Test
    fun `test mid-cycle join proration`() {
        val timeline = CycleTimeline(startDate = startDate, targetActiveDays = 30)

        // Student joins on Aug 11 (day 11 of cycle)
        val joinDate = LocalDate.of(2026, 8, 11)
        val member = MemberMealInput(
            userId = "joiner",
            fullName = "Mid Joiner",
            joinDate = joinDate,
            leaveDate = null,
            memberMealUnits = BigDecimal("35.0"),
            guestMealUnits = BigDecimal.ZERO,
            totalDeposits = BigDecimal("3500.0")
        )

        val result = FinancialCalculationEngine.calculateSettlement(
            timeline = timeline,
            asOfDate = LocalDate.of(2026, 8, 30),
            members = listOf(member),
            expensesTotal = BigDecimal("2800.00")
        )

        val summary = result.memberSummaries.first()
        assertTrue(summary.isProrated)
        assertEquals(joinDate, summary.proratedJoinDate)
        assertNull(summary.proratedLeaveDate)
        assertEquals(20, summary.activeDays) // Aug 11 to Aug 30 = 20 days
        assertEquals(BigDecimal("2800.00"), summary.mealCost)
        assertEquals(BigDecimal("700.00"), summary.netBalance)
        assertFalse(summary.hasNegativeBalance)
    }

    @Test
    fun `test mid-cycle leave proration`() {
        val timeline = CycleTimeline(startDate = startDate, targetActiveDays = 30)

        // Student leaves on Aug 20 (day 20 of cycle)
        val leaveDate = LocalDate.of(2026, 8, 20)
        val member = MemberMealInput(
            userId = "leaver",
            fullName = "Early Leaver",
            joinDate = startDate,
            leaveDate = leaveDate,
            memberMealUnits = BigDecimal("38.0"),
            guestMealUnits = BigDecimal.ZERO,
            totalDeposits = BigDecimal("4000.0")
        )

        val result = FinancialCalculationEngine.calculateSettlement(
            timeline = timeline,
            asOfDate = LocalDate.of(2026, 8, 30),
            members = listOf(member),
            expensesTotal = BigDecimal("3800.00")
        )

        val summary = result.memberSummaries.first()
        assertTrue(summary.isProrated)
        assertNull(summary.proratedJoinDate)
        assertEquals(leaveDate, summary.proratedLeaveDate)
        assertEquals(20, summary.activeDays) // Aug 1 to Aug 20 = 20 days
        assertEquals(BigDecimal("3800.00"), summary.mealCost)
        assertEquals(BigDecimal("200.00"), summary.netBalance)
        assertFalse(summary.hasNegativeBalance)
    }

    @Test
    fun `test guest meals charged to host student account`() {
        val timeline = CycleTimeline(startDate = startDate, targetActiveDays = 30)

        // Student hosts 5 guest meal units
        val host = MemberMealInput(
            userId = "host1",
            fullName = "Host Student",
            joinDate = startDate,
            memberMealUnits = BigDecimal("45.0"),
            guestMealUnits = BigDecimal("5.0"),
            totalDeposits = BigDecimal("5000.0")
        )

        // Total units = 50. Total expense = 4,000. Rate = 80.00
        val result = FinancialCalculationEngine.calculateSettlement(
            timeline = timeline,
            asOfDate = LocalDate.of(2026, 8, 30),
            members = listOf(host),
            expensesTotal = BigDecimal("4000.00")
        )

        val summary = result.memberSummaries.first()
        assertEquals(BigDecimal("80.0000"), result.mealRate)
        assertEquals(BigDecimal("3600.00"), summary.mealCost)   // 45 * 80
        assertEquals(BigDecimal("400.00"), summary.guestCost)   // 5 * 80
        assertEquals(BigDecimal("4000.00"), summary.totalCost)  // 3600 + 400
        assertEquals(BigDecimal("1000.00"), summary.netBalance) // 5000 - 4000
        assertFalse(summary.hasNegativeBalance)
    }

    @Test
    fun `test negative balance is detected and flagged`() {
        val timeline = CycleTimeline(startDate = startDate, targetActiveDays = 30)

        val studentWithLowDeposit = MemberMealInput(
            userId = "delinquent",
            fullName = "Low Deposit Diner",
            joinDate = startDate,
            memberMealUnits = BigDecimal("50.0"),
            guestMealUnits = BigDecimal.ZERO,
            totalDeposits = BigDecimal("1000.0") // Low deposit
        )

        // Rate = 100.00 -> Cost = 5000.00. Net = 1000 - 5000 = -4000.00
        val result = FinancialCalculationEngine.calculateSettlement(
            timeline = timeline,
            asOfDate = LocalDate.of(2026, 8, 30),
            members = listOf(studentWithLowDeposit),
            expensesTotal = BigDecimal("5000.00")
        )

        val summary = result.memberSummaries.first()
        assertEquals(BigDecimal("-4000.00"), summary.netBalance)
        assertTrue(summary.hasNegativeBalance, "Negative balance must be flagged true")
    }

    @Test
    fun `test 4-tier expense engine separates meal variable from fixed overhead`() {
        val timeline = CycleTimeline(startDate = startDate, targetActiveDays = 30)

        // 2 members: A (60 meals), B (40 meals). Total meals = 100
        val members = listOf(
            MemberMealInput("A", "Alice", startDate, null, BigDecimal("60.0"), BigDecimal.ZERO, BigDecimal("10000.0")),
            MemberMealInput("B", "Bob", startDate, null, BigDecimal("40.0"), BigDecimal.ZERO, BigDecimal("10000.0"))
        )

        // Expenses:
        // MEAL_VARIABLE: 6,000 (Grocery)
        // FIXED_OVERHEAD: 4,000 (Cook salary 3000 + Gas 1000)
        val expenses = listOf(
            ExpenseItemInput(id = "e1", category = com.example.messmate_backend.model.enums.ExpenseCategory.MEAL_VARIABLE, amount = BigDecimal("6000.00")),
            ExpenseItemInput(id = "e2", category = com.example.messmate_backend.model.enums.ExpenseCategory.FIXED_OVERHEAD, amount = BigDecimal("3000.00")),
            ExpenseItemInput(id = "e3", category = com.example.messmate_backend.model.enums.ExpenseCategory.FIXED_OVERHEAD, amount = BigDecimal("1000.00"))
        )

        val result = FinancialCalculationEngine.calculateSettlement(
            timeline = timeline,
            asOfDate = LocalDate.of(2026, 8, 30),
            members = members,
            expenses = expenses,
            isFinal = true
        )

        // Rule 1: Meal Rate = 6000 / 100 = 60.0000 (Fixed overhead does NOT inflate meal rate!)
        assertEquals(BigDecimal("60.0000"), result.mealRate)
        assertEquals(BigDecimal("6000.00"), result.mealVariableExpenses)
        assertEquals(BigDecimal("4000.00"), result.fixedOverheadExpenses)
        assertEquals(BigDecimal("10000.00"), result.totalExpenses)

        // Rule 2: Fixed Overhead per member = 4000 / 2 = 2000.00
        val alice = result.memberSummaries.first { it.userId == "A" }
        val bob = result.memberSummaries.first { it.userId == "B" }

        assertEquals(BigDecimal("3600.00"), alice.mealCost) // 60 * 60
        assertEquals(BigDecimal("2000.00"), alice.fixedOverheadCost)
        assertEquals(BigDecimal("5600.00"), alice.totalCost) // 3600 + 2000
        assertEquals(BigDecimal("4400.00"), alice.netBalance) // 10000 - 5600

        assertEquals(BigDecimal("2400.00"), bob.mealCost) // 40 * 60
        assertEquals(BigDecimal("2000.00"), bob.fixedOverheadCost)
        assertEquals(BigDecimal("4400.00"), bob.totalCost) // 2400 + 2000
        assertEquals(BigDecimal("5600.00"), bob.netBalance) // 10000 - 4400
    }

    @Test
    fun `test individual direct charges charged 100 percent to target member`() {
        val timeline = CycleTimeline(startDate = startDate, targetActiveDays = 30)

        val members = listOf(
            MemberMealInput("A", "Alice", startDate, null, BigDecimal("10.0"), BigDecimal.ZERO, BigDecimal("5000.0")),
            MemberMealInput("B", "Bob", startDate, null, BigDecimal("10.0"), BigDecimal.ZERO, BigDecimal("5000.0"))
        )

        // Meal Rate = 0. Individual Direct charge for Bob = 1200 (seat rent)
        val expenses = listOf(
            ExpenseItemInput(
                id = "e_rent",
                category = com.example.messmate_backend.model.enums.ExpenseCategory.INDIVIDUAL_DIRECT,
                amount = BigDecimal("1200.00"),
                targetMemberId = "B"
            )
        )

        val result = FinancialCalculationEngine.calculateSettlement(
            timeline = timeline,
            asOfDate = LocalDate.of(2026, 8, 30),
            members = members,
            expenses = expenses
        )

        val alice = result.memberSummaries.first { it.userId == "A" }
        val bob = result.memberSummaries.first { it.userId == "B" }

        assertEquals(BigDecimal.ZERO.setScale(2), alice.individualDirectCost)
        assertEquals(BigDecimal("1200.00"), bob.individualDirectCost)
        assertEquals(BigDecimal("3800.00"), bob.netBalance) // 5000 - 1200
    }

    @Test
    fun `test ad hoc special event opt in split among selected participants only`() {
        val timeline = CycleTimeline(startDate = startDate, targetActiveDays = 30)

        // 3 members: A, B, C
        val members = listOf(
            MemberMealInput("A", "Alice", startDate, null, BigDecimal("10.0"), BigDecimal.ZERO, BigDecimal("5000.0")),
            MemberMealInput("B", "Bob", startDate, null, BigDecimal("10.0"), BigDecimal.ZERO, BigDecimal("5000.0")),
            MemberMealInput("C", "Charlie", startDate, null, BigDecimal("10.0"), BigDecimal.ZERO, BigDecimal("5000.0"))
        )

        // BBQ Feast of 1,500 BDT attended ONLY by Alice and Bob
        val expenses = listOf(
            ExpenseItemInput(
                id = "bbq",
                category = com.example.messmate_backend.model.enums.ExpenseCategory.AD_HOC_SPECIAL,
                amount = BigDecimal("1500.00"),
                participantIds = listOf("A", "B")
            )
        )

        val result = FinancialCalculationEngine.calculateSettlement(
            timeline = timeline,
            asOfDate = LocalDate.of(2026, 8, 30),
            members = members,
            expenses = expenses
        )

        val alice = result.memberSummaries.first { it.userId == "A" }
        val bob = result.memberSummaries.first { it.userId == "B" }
        val charlie = result.memberSummaries.first { it.userId == "C" }

        // 1500 / 2 = 750 each for Alice and Bob; Charlie paid 0
        assertEquals(BigDecimal("750.00"), alice.adHocSpecialCost)
        assertEquals(BigDecimal("750.00"), bob.adHocSpecialCost)
        assertEquals(BigDecimal.ZERO.setScale(2), charlie.adHocSpecialCost)
    }

    @Test
    fun `test complete final member bill settlement with all 4 tiers`() {
        val timeline = CycleTimeline(startDate = startDate, targetActiveDays = 30)

        // 2 members:
        // Host (Alice): 30 meals + 10 guest meals = 40 meals. Deposit: 8,000
        // Bob: 20 meals. Deposit: 6,000
        // Total meals = 60
        val members = listOf(
            MemberMealInput("A", "Alice", startDate, null, BigDecimal("30.0"), BigDecimal("10.0"), BigDecimal("8000.0")),
            MemberMealInput("B", "Bob", startDate, null, BigDecimal("20.0"), BigDecimal.ZERO, BigDecimal("6000.0"))
        )

        val expenses = listOf(
            // 1. Variable groceries: 3,000 -> Meal rate = 3000 / 60 = 50.0000
            ExpenseItemInput("v1", com.example.messmate_backend.model.enums.ExpenseCategory.MEAL_VARIABLE, BigDecimal("3000.00")),
            // 2. Fixed overhead: 2,000 -> 1,000 per member (N=2)
            ExpenseItemInput("f1", com.example.messmate_backend.model.enums.ExpenseCategory.FIXED_OVERHEAD, BigDecimal("2000.00")),
            // 3. Individual charge: 500 for Alice (private room heater electric)
            ExpenseItemInput("i1", com.example.messmate_backend.model.enums.ExpenseCategory.INDIVIDUAL_DIRECT, BigDecimal("500.00"), targetMemberId = "A"),
            // 4. Ad-hoc feast: 800 attended by Alice & Bob (400 each)
            ExpenseItemInput("a1", com.example.messmate_backend.model.enums.ExpenseCategory.AD_HOC_SPECIAL, BigDecimal("800.00"), participantIds = listOf("A", "B"))
        )

        val result = FinancialCalculationEngine.calculateSettlement(
            timeline = timeline,
            asOfDate = LocalDate.of(2026, 8, 30),
            members = members,
            expenses = expenses,
            isFinal = true
        )

        assertEquals(BigDecimal("50.0000"), result.mealRate)

        val alice = result.memberSummaries.first { it.userId == "A" }
        // Alice variable: (30 + 10) * 50 = 2000
        assertEquals(BigDecimal("1500.00"), alice.mealCost)
        assertEquals(BigDecimal("500.00"), alice.guestCost)
        assertEquals(BigDecimal("1000.00"), alice.fixedOverheadCost)
        assertEquals(BigDecimal("500.00"), alice.individualDirectCost)
        assertEquals(BigDecimal("400.00"), alice.adHocSpecialCost)
        // Alice total = 2000 + 1000 + 500 + 400 = 3900.00
        assertEquals(BigDecimal("3900.00"), alice.totalCost)
        // Alice net balance = 8000 - 3900 = 4100.00
        assertEquals(BigDecimal("4100.00"), alice.netBalance)

        val bob = result.memberSummaries.first { it.userId == "B" }
        // Bob variable: 20 * 50 = 1000
        assertEquals(BigDecimal("1000.00"), bob.mealCost)
        assertEquals(BigDecimal("1000.00"), bob.fixedOverheadCost)
        assertEquals(BigDecimal.ZERO.setScale(2), bob.individualDirectCost)
        assertEquals(BigDecimal("400.00"), bob.adHocSpecialCost)
        // Bob total = 1000 + 1000 + 0 + 400 = 2400.00
        assertEquals(BigDecimal("2400.00"), bob.totalCost)
        // Bob net balance = 6000 - 2400 = 3600.00
        assertEquals(BigDecimal("3600.00"), bob.netBalance)
    }

    @Test
    fun `test early-cycle low denominator volatility detection and bad expense recovery`() {
        val timeline = CycleTimeline(startDate = startDate, targetActiveDays = 30)

        // Early cycle scenario: Only 1 total meal unit consumed so far across 2 members
        // Member 1 (Manager/Sazib): 1 meal unit, 8520 deposit
        // Member 2 (Student/Shakil): 0 meal units, 10560 deposit
        val members = listOf(
            MemberMealInput("sazib", "Sazib Hossain", startDate, null, BigDecimal("1.0"), BigDecimal.ZERO, BigDecimal("8520.0")),
            MemberMealInput("shakil", "Shakil Hossain", startDate, null, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal("10560.0"))
        )

        val legitimateExpense = ExpenseItemInput(
            id = "exp-legit",
            category = com.example.messmate_backend.model.enums.ExpenseCategory.MEAL_VARIABLE,
            amount = BigDecimal("1000.00")
        )

        // Mistyped / absurd garbage test expense
        val badExpense = ExpenseItemInput(
            id = "exp-bad",
            category = com.example.messmate_backend.model.enums.ExpenseCategory.MEAL_VARIABLE,
            amount = BigDecimal("222322.00")
        )

        // 1. Calculate with the bad expense included
        val volatileResult = FinancialCalculationEngine.calculateSettlement(
            timeline = timeline,
            asOfDate = startDate.plusDays(1),
            members = members,
            expenses = listOf(legitimateExpense, badExpense),
            isFinal = false
        )

        // Volatility flag should be raised because counted units (1.0) < 15.0
        assertTrue(volatileResult.isRateVolatile)
        assertNotNull(volatileResult.volatilityReason)
        assertEquals(BigDecimal("223322.00"), volatileResult.totalExpenses)
        assertEquals(BigDecimal("1.00"), volatileResult.totalCountedUnits)
        assertEquals(BigDecimal("223322.0000"), volatileResult.mealRate)

        val sazibVolatile = volatileResult.memberSummaries.first { it.userId == "sazib" }
        // 1 unit * 223,322 = 223,322 cost, deposit 8,520 -> -214,802 deficit
        assertEquals(BigDecimal("-214802.00"), sazibVolatile.netBalance)
        assertTrue(sazibVolatile.hasNegativeBalance)

        // 2. Now simulate DELETING the bad expense (only legitimate expense remains)
        val correctedResult = FinancialCalculationEngine.calculateSettlement(
            timeline = timeline,
            asOfDate = startDate.plusDays(1),
            members = members,
            expenses = listOf(legitimateExpense),
            isFinal = false
        )

        // Still volatile because units < 15, but meal rate is sane
        assertTrue(correctedResult.isRateVolatile)
        assertEquals(BigDecimal("1000.00"), correctedResult.totalExpenses)
        assertEquals(BigDecimal("1.00"), correctedResult.totalCountedUnits)
        assertEquals(BigDecimal("1000.0000"), correctedResult.mealRate)

        val sazibCorrected = correctedResult.memberSummaries.first { it.userId == "sazib" }
        // 1 unit * 1,000 = 1,000 cost, deposit 8,520 -> +7,520 positive balance!
        assertEquals(BigDecimal("7520.00"), sazibCorrected.netBalance)
        assertFalse(sazibCorrected.hasNegativeBalance)

        val shakilCorrected = correctedResult.memberSummaries.first { it.userId == "shakil" }
        assertEquals(BigDecimal("10560.00"), shakilCorrected.netBalance)
    }

    @Test
    fun `test 8180 worked example with expense correction and divisor N transparency`() {
        val timeline = CycleTimeline(startDate = startDate, targetActiveDays = 30)

        // 3 members: 2 active, 1 removed member (leaveDate != null)
        val members = listOf(
            MemberMealInput("alice", "Alice", startDate, null, BigDecimal("30.0"), BigDecimal.ZERO, BigDecimal("5000.0")),
            MemberMealInput("bob", "Bob", startDate, null, BigDecimal("26.0"), BigDecimal.ZERO, BigDecimal("4000.0")),
            MemberMealInput("charlie", "Charlie", startDate, startDate.plusDays(10), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal("1000.0"))
        )

        // 8,180 worked example:
        // Variable: 6,180.00
        // Fixed: 2,000.00
        // Correction: -180.00 on MEAL_VARIABLE
        val expenses = listOf(
            ExpenseItemInput(
                id = "exp-1",
                category = com.example.messmate_backend.model.enums.ExpenseCategory.MEAL_VARIABLE,
                amount = BigDecimal("6180.00")
            ),
            ExpenseItemInput(
                id = "exp-2",
                category = com.example.messmate_backend.model.enums.ExpenseCategory.FIXED_OVERHEAD,
                amount = BigDecimal("2000.00")
            ),
            ExpenseItemInput(
                id = "exp-3-correction",
                category = com.example.messmate_backend.model.enums.ExpenseCategory.MEAL_VARIABLE,
                amount = BigDecimal("-180.00")
            )
        )

        val result = FinancialCalculationEngine.calculateSettlement(
            timeline = timeline,
            asOfDate = startDate.plusDays(29),
            members = members,
            expenses = expenses,
            isFinal = true
        )

        // Divisor N transparency
        assertEquals(3, result.divisorN, "Divisor N must be 3 (all non-chef members)")
        assertEquals(1, result.removedMemberCount, "Removed member count must be 1 (Charlie)")

        // Totals:
        // Total expenses: 6,180 + 2,000 - 180 = 8,000.00
        assertEquals(BigDecimal("8000.00"), result.totalExpenses)
        // Consumed units = 30 + 26 = 56.00
        assertEquals(BigDecimal("56.00"), result.totalCountedUnits)
        // Effective meal rate: 6,000.00 / 56 = 107.1429
        assertEquals(BigDecimal("107.1429"), result.mealRate)

        // Fixed overhead per member = 2,000 / 3 = 666.67
        val fixedExpected = BigDecimal("2000.00").divide(BigDecimal(3), 2, java.math.RoundingMode.HALF_UP)
        assertEquals(BigDecimal("666.67"), fixedExpected)

        val alice = result.memberSummaries.first { it.userId == "alice" }
        // Alice variable cost: 30 * 107.1429 = 3214.29
        assertEquals(BigDecimal("3214.29"), alice.mealCost)
        assertEquals(BigDecimal("666.67"), alice.fixedOverheadCost)
        // Alice total cost = 3214.29 + 666.67 = 3880.96
        assertEquals(BigDecimal("3880.96"), alice.totalCost)
        // Alice net balance = 5000 - 3880.96 = 1119.04
        assertEquals(BigDecimal("1119.04"), alice.netBalance)
        assertFalse(alice.hasNegativeBalance)

        val charlie = result.memberSummaries.first { it.userId == "charlie" }
        // Charlie consumed 0 meals, but pays 1/N fixed overhead
        assertEquals(BigDecimal.ZERO.setScale(2), charlie.mealCost)
        assertEquals(BigDecimal("666.67"), charlie.fixedOverheadCost)
        assertEquals(BigDecimal("666.67"), charlie.totalCost)
        // Charlie net balance = 1000 - 666.67 = 333.33
        assertEquals(BigDecimal("333.33"), charlie.netBalance)
    }

    @Test
    fun `test 8180 worked example with units 28-14-7-7 and corrections`() {
        val timeline = CycleTimeline(startDate = startDate, targetActiveDays = 30)

        // 4 members with units 28, 14, 7, 7 (Total units = 56)
        val initialMembers = listOf(
            MemberMealInput("m1", "Member 1", startDate, null, BigDecimal("28.0"), BigDecimal.ZERO, BigDecimal("4000.00")),
            MemberMealInput("m2", "Member 2", startDate, null, BigDecimal("14.0"), BigDecimal.ZERO, BigDecimal("2500.00")),
            MemberMealInput("m3", "Member 3", startDate, null, BigDecimal("7.0"), BigDecimal.ZERO, BigDecimal("1500.00")),
            MemberMealInput("m4", "Member 4", startDate, null, BigDecimal("7.0"), BigDecimal.ZERO, BigDecimal("1000.00"))
        )

        // 8,180 BDT expenses: meal 6,180 + fixed 2,000
        val initialExpenses = listOf(
            ExpenseItemInput("e1", com.example.messmate_backend.model.enums.ExpenseCategory.MEAL_VARIABLE, BigDecimal("6180.00")),
            ExpenseItemInput("e2", com.example.messmate_backend.model.enums.ExpenseCategory.FIXED_OVERHEAD, BigDecimal("2000.00"))
        )

        // Stage 1: Before corrections
        val result1 = FinancialCalculationEngine.calculateSettlement(
            timeline = timeline,
            asOfDate = startDate.plusDays(29),
            members = initialMembers,
            expenses = initialExpenses,
            isFinal = true
        )

        assertEquals(BigDecimal("8180.00"), result1.totalExpenses)
        assertEquals(BigDecimal("6180.00"), result1.mealVariableExpenses)
        assertEquals(BigDecimal("2000.00"), result1.fixedOverheadExpenses)
        assertEquals(BigDecimal("56.00"), result1.totalCountedUnits)
        assertEquals(BigDecimal("110.3571"), result1.mealRate)
        assertEquals(4, result1.divisorN)
        assertEquals(0, result1.removedMemberCount)

        val m1_1 = result1.memberSummaries.first { it.userId == "m1" }
        assertEquals(BigDecimal("3090.00"), m1_1.mealCost)
        assertEquals(BigDecimal("500.00"), m1_1.fixedOverheadCost)
        assertEquals(BigDecimal("3590.00"), m1_1.totalCost)
        assertEquals(BigDecimal("410.00"), m1_1.netBalance)
        assertEquals(4, m1_1.divisorN)

        val m4_1 = result1.memberSummaries.first { it.userId == "m4" }
        assertEquals(BigDecimal("772.50"), m4_1.mealCost)
        assertEquals(BigDecimal("500.00"), m4_1.fixedOverheadCost)
        assertEquals(BigDecimal("1272.50"), m4_1.totalCost)
        assertEquals(BigDecimal("-272.50"), m4_1.netBalance)
        assertTrue(m4_1.hasNegativeBalance)

        // Stage 2: Add expense correction (-180.00 on meal) and deposit correction (-500.00 on m1)
        val correctedExpenses = initialExpenses + listOf(
            ExpenseItemInput("e1-corr", com.example.messmate_backend.model.enums.ExpenseCategory.MEAL_VARIABLE, BigDecimal("-180.00"))
        )
        // M1 deposit becomes 4,000 - 500 = 3,500
        val correctedMembers = listOf(
            MemberMealInput("m1", "Member 1", startDate, null, BigDecimal("28.0"), BigDecimal.ZERO, BigDecimal("3500.00")),
            MemberMealInput("m2", "Member 2", startDate, null, BigDecimal("14.0"), BigDecimal.ZERO, BigDecimal("2500.00")),
            MemberMealInput("m3", "Member 3", startDate, null, BigDecimal("7.0"), BigDecimal.ZERO, BigDecimal("1500.00")),
            MemberMealInput("m4", "Member 4", startDate, null, BigDecimal("7.0"), BigDecimal.ZERO, BigDecimal("1000.00"))
        )

        val result2 = FinancialCalculationEngine.calculateSettlement(
            timeline = timeline,
            asOfDate = startDate.plusDays(29),
            members = correctedMembers,
            expenses = correctedExpenses,
            isFinal = true
        )

        // New totals: 8,180 - 180 = 8,000.00; meal variable = 6,000.00
        assertEquals(BigDecimal("8000.00"), result2.totalExpenses)
        assertEquals(BigDecimal("6000.00"), result2.mealVariableExpenses)
        assertEquals(BigDecimal("2000.00"), result2.fixedOverheadExpenses)
        assertEquals(BigDecimal("56.00"), result2.totalCountedUnits)
        assertEquals(BigDecimal("107.1429"), result2.mealRate)

        val m1_2 = result2.memberSummaries.first { it.userId == "m1" }
        assertEquals(BigDecimal("3000.00"), m1_2.mealCost)
        assertEquals(BigDecimal("500.00"), m1_2.fixedOverheadCost)
        assertEquals(BigDecimal("3500.00"), m1_2.totalCost)
        assertEquals(BigDecimal("3500.00"), m1_2.totalDeposits)
        assertEquals(BigDecimal("0.00"), m1_2.netBalance)

        val m2_2 = result2.memberSummaries.first { it.userId == "m2" }
        assertEquals(BigDecimal("1500.00"), m2_2.mealCost)
        assertEquals(BigDecimal("500.00"), m2_2.fixedOverheadCost)
        assertEquals(BigDecimal("2000.00"), m2_2.totalCost)
        assertEquals(BigDecimal("500.00"), m2_2.netBalance)

        val m3_2 = result2.memberSummaries.first { it.userId == "m3" }
        assertEquals(BigDecimal("750.00"), m3_2.mealCost)
        assertEquals(BigDecimal("500.00"), m3_2.fixedOverheadCost)
        assertEquals(BigDecimal("1250.00"), m3_2.totalCost)
        assertEquals(BigDecimal("250.00"), m3_2.netBalance)

        val m4_2 = result2.memberSummaries.first { it.userId == "m4" }
        assertEquals(BigDecimal("750.00"), m4_2.mealCost)
        assertEquals(BigDecimal("500.00"), m4_2.fixedOverheadCost)
        assertEquals(BigDecimal("1250.00"), m4_2.totalCost)
        assertEquals(BigDecimal("-250.00"), m4_2.netBalance)
        assertTrue(m4_2.hasNegativeBalance)
    }
}

