package com.example.messmate_backend

import com.example.messmate_backend.dto.*
import com.example.messmate_backend.entity.*
import com.example.messmate_backend.model.enums.*
import com.example.messmate_backend.repository.*
import com.example.messmate_backend.service.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

@SpringBootTest
class StickyMealStateHermeticTest {

    @Autowired
    private lateinit var authService: AuthService

    @Autowired
    private lateinit var messService: MessService

    @Autowired
    private lateinit var mealService: MealService

    @Autowired
    private lateinit var chefService: ChefService

    @Autowired
    private lateinit var cycleCalculationService: CycleCalculationService

    @Autowired
    private lateinit var effectiveMealService: EffectiveMealService

    @Autowired
    private lateinit var diningCycleRepository: DiningCycleRepository

    @Autowired
    private lateinit var cycleConfigRepository: CycleConfigurationRepository

    @Autowired
    private lateinit var diningConfigRepository: DiningConfigurationRepository

    @Autowired
    private lateinit var membershipRepository: MessMembershipRepository

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var dailyMealStatusRepository: DailyMealStatusRepository

    @Autowired
    private lateinit var cyclePausedDayRepository: CyclePausedDayRepository

    @Autowired
    private lateinit var balanceLedgerRepository: BalanceLedgerRepository

    @Autowired
    private lateinit var expenseRepository: ExpenseRepository

    @Autowired
    private lateinit var depositRepository: DepositRepository

    private val dhakaZone = ZoneId.of("Asia/Dhaka")

    private fun createTestMessWithMembers(prefix: String): Triple<MealDto, String, String> {
        val uid = UUID.randomUUID().toString().take(6)
        val managerEmail = "${prefix}_mgr_$uid@univ.edu"
        val studentEmail = "${prefix}_std_$uid@univ.edu"

        authService.register(RegisterRequest(email = managerEmail, password = "Password123!", fullName = "Manager", roomNumber = "M1"))
        authService.register(RegisterRequest(email = studentEmail, password = "Password123!", fullName = "Student", roomNumber = "S1"))

        val mess = messService.createMess(
            managerEmail,
            CreateMealRequest(
                name = "$prefix Mess $uid",
                targetActiveDays = 30,
                breakfastMultiplier = BigDecimal("0.50"),
                lunchMultiplier = BigDecimal("1.00"),
                dinnerMultiplier = BigDecimal("1.00")
            )
        )

        val joinReq = messService.submitJoinRequest(studentEmail, SubmitJoinRequest(code = mess.code))
        messService.reviewJoinRequest(mess.id, joinReq.id, ReviewJoinRequest(approved = true), managerEmail)

        return Triple(mess, managerEmail, studentEmail)
    }

    // SCENARIO 1: New member: all enabled sessions ON from join date
    @Test
    @Transactional
    fun `scenario 1 - new member has all enabled sessions ON from join date`() {
        val (mess, _, studentEmail) = createTestMessWithMembers("s1")
        val student = userRepository.findByEmail(studentEmail).orElseThrow()
        val membership = membershipRepository.findByUserIdAndStatus(student.id, MembershipStatus.ACTIVE).orElseThrow()
        val cycle = diningCycleRepository.findFirstByMessIdAndStatus(mess.id, CycleStatus.ACTIVE).orElseThrow()
        val cycleConfig = cycleConfigRepository.findByCycleId(cycle.id).orElseThrow()

        val joinLocalDate = membership.joinDate.toLocalDate()

        // Verify status on join date without any explicit manual row
        val lunchStatus = effectiveMealService.getEffectiveMealStatus(
            member = membership,
            date = joinLocalDate,
            session = MealSession.LUNCH,
            cycleConfig = cycleConfig,
            diningConfig = null,
            pausedDays = emptyList(),
            manualRowsInCycle = emptyList()
        )
        assertEquals(MealStatus.ON, lunchStatus.status, "New member lunch must be ON initially")
        assertEquals(BigDecimal("1.00"), lunchStatus.unitValue)
        assertFalse(lunchStatus.isAutoCarried)

        val dinnerStatus = effectiveMealService.getEffectiveMealStatus(
            member = membership,
            date = joinLocalDate,
            session = MealSession.DINNER,
            cycleConfig = cycleConfig,
            diningConfig = null,
            pausedDays = emptyList(),
            manualRowsInCycle = emptyList()
        )
        assertEquals(MealStatus.ON, dinnerStatus.status, "New member dinner must be ON initially")
        assertEquals(BigDecimal("1.00"), dinnerStatus.unitValue)
    }

    // SCENARIO 2: ON stays ON; OFF toggle on day D makes D and following days OFF until toggled ON again
    @Test
    @Transactional
    fun `scenario 2 - ON stays ON and OFF toggle carries forward until toggled ON again`() {
        val (mess, managerEmail, studentEmail) = createTestMessWithMembers("s2")
        val student = userRepository.findByEmail(studentEmail).orElseThrow()
        val membership = membershipRepository.findByUserIdAndStatus(student.id, MembershipStatus.ACTIVE).orElseThrow()
        val cycle = diningCycleRepository.findFirstByMessIdAndStatus(mess.id, CycleStatus.ACTIVE).orElseThrow()
        val cycleConfig = cycleConfigRepository.findByCycleId(cycle.id).orElseThrow()

        val d1 = cycle.startDate
        val d2 = d1.plusDays(1)
        val d3 = d1.plusDays(2)
        val d4 = d1.plusDays(3)

        // Day 1 & Day 2: Initially ON without rows
        val manualRows = mutableListOf<DailyMealStatus>()

        var resD1 = effectiveMealService.getEffectiveMealStatus(membership, d1, MealSession.LUNCH, cycleConfig, null, emptyList(), manualRows)
        var resD2 = effectiveMealService.getEffectiveMealStatus(membership, d2, MealSession.LUNCH, cycleConfig, null, emptyList(), manualRows)
        assertEquals(MealStatus.ON, resD1.status)
        assertEquals(MealStatus.ON, resD2.status)

        // Manager overrides Day 2 to OFF
        val offRow = dailyMealStatusRepository.save(
            DailyMealStatus(cycleId = cycle.id, messId = mess.id, userId = student.id, date = d2, session = MealSession.LUNCH, status = MealStatus.OFF, unitValue = BigDecimal.ZERO)
        )
        manualRows.add(offRow)

        // Day 2 and Day 3 must now be OFF
        resD2 = effectiveMealService.getEffectiveMealStatus(membership, d2, MealSession.LUNCH, cycleConfig, null, emptyList(), manualRows)
        var resD3 = effectiveMealService.getEffectiveMealStatus(membership, d3, MealSession.LUNCH, cycleConfig, null, emptyList(), manualRows)
        assertEquals(MealStatus.OFF, resD2.status)
        assertEquals(MealStatus.OFF, resD3.status, "Day 3 must carry OFF forward from Day 2")

        // Manager overrides Day 4 back to ON
        val onRow = dailyMealStatusRepository.save(
            DailyMealStatus(cycleId = cycle.id, messId = mess.id, userId = student.id, date = d4, session = MealSession.LUNCH, status = MealStatus.ON, unitValue = BigDecimal("1.00"))
        )
        manualRows.add(onRow)

        val resD4 = effectiveMealService.getEffectiveMealStatus(membership, d4, MealSession.LUNCH, cycleConfig, null, emptyList(), manualRows)
        val resD5 = effectiveMealService.getEffectiveMealStatus(membership, d4.plusDays(1), MealSession.LUNCH, cycleConfig, null, emptyList(), manualRows)
        assertEquals(MealStatus.ON, resD4.status)
        assertEquals(MealStatus.ON, resD5.status, "Day 5 must carry ON forward from Day 4")
    }

    // SCENARIO 3: Sessions independent (lunch OFF does not affect dinner)
    @Test
    @Transactional
    fun `scenario 3 - sessions are independent`() {
        val (mess, _, studentEmail) = createTestMessWithMembers("s3")
        val student = userRepository.findByEmail(studentEmail).orElseThrow()
        val membership = membershipRepository.findByUserIdAndStatus(student.id, MembershipStatus.ACTIVE).orElseThrow()
        val cycle = diningCycleRepository.findFirstByMessIdAndStatus(mess.id, CycleStatus.ACTIVE).orElseThrow()
        val cycleConfig = cycleConfigRepository.findByCycleId(cycle.id).orElseThrow()

        val date = cycle.startDate.plusDays(1)
        val manualRows = listOf(
            DailyMealStatus(cycleId = cycle.id, messId = mess.id, userId = student.id, date = date, session = MealSession.LUNCH, status = MealStatus.OFF, unitValue = BigDecimal.ZERO)
        )

        val lunchRes = effectiveMealService.getEffectiveMealStatus(membership, date, MealSession.LUNCH, cycleConfig, null, emptyList(), manualRows)
        val dinnerRes = effectiveMealService.getEffectiveMealStatus(membership, date, MealSession.DINNER, cycleConfig, null, emptyList(), manualRows)

        assertEquals(MealStatus.OFF, lunchRes.status, "Lunch must be OFF")
        assertEquals(MealStatus.ON, dinnerRes.status, "Dinner must remain ON independently")
    }

    // SCENARIO 4: Toggle before cutoff = effective today; after cutoff = effective tomorrow; toggle API rejects request with date
    @Test
    @Transactional
    fun `scenario 4 - toggle cutoff behavior and date rejection in member API`() {
        val (mess, _, studentEmail) = createTestMessWithMembers("s4")
        val today = LocalDate.now(dhakaZone)

        // 1. Toggle API rejects any request that includes a date
        val ex = assertThrows<ResponseStatusException> {
            mealService.toggleMeal(
                studentEmail,
                ToggleMealRequest(session = MealSession.LUNCH, status = MealStatus.OFF, date = today)
            )
        }
        assertTrue(ex.reason?.contains("Members cannot select dates") == true)

        // 2. Normal toggle without date
        val cycle = diningCycleRepository.findFirstByMessIdAndStatus(mess.id, CycleStatus.ACTIVE).orElseThrow()
        val cycleConfig = cycleConfigRepository.findByCycleId(cycle.id).orElseThrow()

        // Set lunch cutoff to 23:59 so now < cutoff
        cycleConfig.lunchCutoff = "23:59"
        cycleConfigRepository.save(cycleConfig)

        val beforeCutoffRes = mealService.toggleMeal(
            studentEmail,
            ToggleMealRequest(session = MealSession.LUNCH, status = MealStatus.OFF)
        )
        assertEquals(today, beforeCutoffRes.effectiveFrom)
        assertEquals(MealStatus.OFF, beforeCutoffRes.currentStateToday)
        assertNull(beforeCutoffRes.pendingState)

        // Set lunch cutoff to 00:00 so now >= cutoff
        cycleConfig.lunchCutoff = "00:00"
        cycleConfigRepository.save(cycleConfig)

        // Now toggle back to ON after cutoff -> today locked as OFF, applies tomorrow
        val afterCutoffRes = mealService.toggleMeal(
            studentEmail,
            ToggleMealRequest(session = MealSession.LUNCH, status = MealStatus.ON)
        )
        assertEquals(today.plusDays(1), afterCutoffRes.effectiveFrom)
        assertEquals(MealStatus.OFF, afterCutoffRes.currentStateToday, "Today remains locked at current OFF")
        assertEquals(MealStatus.ON, afterCutoffRes.pendingState, "Pending state for tomorrow is ON")
    }

    // SCENARIO 5: Manager override works after cutoff, audited; chef cannot dine; chef cannot toggle meals
    @Test
    @Transactional
    fun `scenario 5 - manager override is audited and chef restrictions enforced`() {
        val (mess, managerEmail, studentEmail) = createTestMessWithMembers("s5")
        val student = userRepository.findByEmail(studentEmail).orElseThrow()
        val studentMembership = membershipRepository.findByUserIdAndStatus(student.id, MembershipStatus.ACTIVE).orElseThrow()

        // Create Chef
        val chefEmail = "chef_s5_${UUID.randomUUID().toString().take(6)}@univ.edu"
        authService.register(RegisterRequest(email = chefEmail, password = "Password123!", fullName = "Chef User", roomNumber = "C1"))
        val chefUser = userRepository.findByEmail(chefEmail).orElseThrow()
        membershipRepository.save(
            MessMembership(messId = mess.id, userId = chefUser.id, role = UserRole.CHEF, status = MembershipStatus.ACTIVE)
        )

        // 1. Chef cannot toggle meals
        val chefEx = assertThrows<ResponseStatusException> {
            mealService.toggleMeal(chefEmail, ToggleMealRequest(session = MealSession.LUNCH, status = MealStatus.OFF))
        }
        assertTrue(chefEx.reason?.contains("Chefs cannot book or toggle meals") == true)

        // 2. Manager cannot override Chef meals
        val chefOverrideEx = assertThrows<ResponseStatusException> {
            mealService.managerOverrideMeal(
                managerEmail,
                ManagerMealOverrideRequest(memberId = chefUser.id, session = MealSession.LUNCH, status = MealStatus.ON)
            )
        }
        assertTrue(chefOverrideEx.reason?.contains("Chefs cannot dine") == true)

        // 3. Manager override for student is audited
        val overrideRes = mealService.managerOverrideMeal(
            managerEmail,
            ManagerMealOverrideRequest(
                memberId = studentMembership.id,
                session = MealSession.LUNCH,
                status = MealStatus.OFF,
                effectiveFrom = LocalDate.now(dhakaZone)
            )
        )
        assertEquals(MealStatus.OFF, overrideRes.status)

        val persisted = dailyMealStatusRepository.findByUserIdAndDateAndSession(student.id, LocalDate.now(dhakaZone), MealSession.LUNCH).orElseThrow()
        assertNotNull(persisted.overriddenById, "Must audit manager user ID")
        assertNotNull(persisted.overriddenAt, "Must audit manager override timestamp")
    }

    // SCENARIO 6: Paused day: units 0 on that day, sticky chain resumes after it
    @Test
    @Transactional
    fun `scenario 6 - paused day units 0 and sticky chain resumes after it`() {
        val (mess, managerEmail, studentEmail) = createTestMessWithMembers("s6")
        val student = userRepository.findByEmail(studentEmail).orElseThrow()
        val membership = membershipRepository.findByUserIdAndStatus(student.id, MembershipStatus.ACTIVE).orElseThrow()
        val cycle = diningCycleRepository.findFirstByMessIdAndStatus(mess.id, CycleStatus.ACTIVE).orElseThrow()
        val cycleConfig = cycleConfigRepository.findByCycleId(cycle.id).orElseThrow()

        val pausedDate = cycle.startDate.plusDays(3)

        val pausedDay = cyclePausedDayRepository.save(
            CyclePausedDay(
                cycleId = cycle.id,
                pausedDate = pausedDate,
                session = MealSession.LUNCH,
                reason = "Holiday"
            )
        )

        val onPausedRes = effectiveMealService.getEffectiveMealStatus(
            member = membership,
            date = pausedDate,
            session = MealSession.LUNCH,
            cycleConfig = cycleConfig,
            diningConfig = null,
            pausedDays = listOf(pausedDay),
            manualRowsInCycle = emptyList()
        )
        assertEquals(MealStatus.OFF, onPausedRes.status)
        assertEquals(BigDecimal.ZERO, onPausedRes.unitValue)

        val afterPausedRes = effectiveMealService.getEffectiveMealStatus(
            member = membership,
            date = pausedDate.plusDays(1),
            session = MealSession.LUNCH,
            cycleConfig = cycleConfig,
            diningConfig = null,
            pausedDays = listOf(pausedDay),
            manualRowsInCycle = emptyList()
        )
        assertEquals(MealStatus.ON, afterPausedRes.status, "Sticky state resumes ON after paused day")
        assertEquals(BigDecimal("1.00"), afterPausedRes.unitValue)
    }

    // SCENARIO 7: joinDate and leaveDate bounds; future dates not counted in the rate
    @Test
    @Transactional
    fun `scenario 7 - member tenure bounds and future dates excluded from calculation`() {
        val (mess, _, studentEmail) = createTestMessWithMembers("s7")
        val student = userRepository.findByEmail(studentEmail).orElseThrow()
        val membership = membershipRepository.findByUserIdAndStatus(student.id, MembershipStatus.ACTIVE).orElseThrow()
        val cycle = diningCycleRepository.findFirstByMessIdAndStatus(mess.id, CycleStatus.ACTIVE).orElseThrow()
        val cycleConfig = cycleConfigRepository.findByCycleId(cycle.id).orElseThrow()

        val beforeJoinDate = membership.joinDate.toLocalDate().minusDays(1)
        val resBeforeJoin = effectiveMealService.getEffectiveMealStatus(
            membership, beforeJoinDate, MealSession.LUNCH, cycleConfig, null, emptyList(), emptyList()
        )
        assertEquals(MealStatus.OFF, resBeforeJoin.status)
        assertEquals(BigDecimal.ZERO, resBeforeJoin.unitValue)
        assertTrue(resBeforeJoin.reason?.contains("Prior to join date") == true)

        val futureDate = LocalDate.now(dhakaZone).plusDays(5)
        val resFutureCalc = effectiveMealService.getEffectiveMealStatus(
            membership, futureDate, MealSession.LUNCH, cycleConfig, null, emptyList(), emptyList(),
            forCalculation = true, asOfDate = LocalDate.now(dhakaZone)
        )
        assertEquals(MealStatus.OFF, resFutureCalc.status)
        assertEquals(BigDecimal.ZERO, resFutureCalc.unitValue)
        assertTrue(resFutureCalc.reason?.contains("Future pre-booking excluded") == true)
    }

    // SCENARIO 8: Sticky chain is per-cycle: new cycle resets to ON; legacy isAutoCarried=true rows ignored
    @Test
    @Transactional
    fun `scenario 8 - sticky chain is per cycle and ignores legacy isAutoCarried rows`() {
        val (mess, managerEmail, studentEmail) = createTestMessWithMembers("s8")
        val student = userRepository.findByEmail(studentEmail).orElseThrow()
        val membership = membershipRepository.findByUserIdAndStatus(student.id, MembershipStatus.ACTIVE).orElseThrow()
        val cycle = diningCycleRepository.findFirstByMessIdAndStatus(mess.id, CycleStatus.ACTIVE).orElseThrow()
        val cycleConfig = cycleConfigRepository.findByCycleId(cycle.id).orElseThrow()

        // 1. Legacy row with isAutoCarried = true must be IGNORED
        val legacyAutoRow = DailyMealStatus(
            cycleId = cycle.id,
            messId = mess.id,
            userId = student.id,
            date = cycle.startDate,
            session = MealSession.LUNCH,
            status = MealStatus.OFF,
            isAutoCarried = true
        )
        val res = effectiveMealService.getEffectiveMealStatus(
            member = membership,
            date = cycle.startDate.plusDays(2),
            session = MealSession.LUNCH,
            cycleConfig = cycleConfig,
            diningConfig = null,
            pausedDays = emptyList(),
            manualRowsInCycle = listOf(legacyAutoRow)
        )
        assertEquals(MealStatus.ON, res.status, "Legacy autoCarried OFF row must be ignored; default remains ON")

        // 2. Finalize Cycle 1 and start Cycle 2 -> everyone resets to ON
        cycleCalculationService.calculateAndSave(mess.id, isFinal = true, callerEmail = managerEmail)
        val cycle2 = cycleCalculationService.startNewCycle(mess.id, StartNewCycleRequest(), managerEmail)
        assertEquals(2, cycle2.cycleNumber)

        val cycle2Config = cycleConfigRepository.findByCycleId(cycle2.id).orElseThrow()
        val c2Res = effectiveMealService.getEffectiveMealStatus(
            member = membership,
            date = cycle2.startDate,
            session = MealSession.LUNCH,
            cycleConfig = cycle2Config,
            diningConfig = null,
            pausedDays = emptyList(),
            manualRowsInCycle = emptyList() // Clean new cycle has no manual rows
        )
        assertEquals(MealStatus.ON, c2Res.status, "New cycle resets to ON")
    }

    // SCENARIO 9: Later manual rows are cleaned when earlier date is toggled; pending row replace/remove
    @Test
    @Transactional
    fun `scenario 9 - later manual rows cleaned and pending row replacement`() {
        val (mess, managerEmail, studentEmail) = createTestMessWithMembers("s9")
        val student = userRepository.findByEmail(studentEmail).orElseThrow()
        val membership = membershipRepository.findByUserIdAndStatus(student.id, MembershipStatus.ACTIVE).orElseThrow()
        val cycle = diningCycleRepository.findFirstByMessIdAndStatus(mess.id, CycleStatus.ACTIVE).orElseThrow()

        val today = LocalDate.now(dhakaZone)
        val tomorrow = today.plusDays(1)
        val dayAfter = today.plusDays(2)

        // Seed manual row for dayAfter
        dailyMealStatusRepository.save(
            DailyMealStatus(cycleId = cycle.id, messId = mess.id, userId = student.id, date = dayAfter, session = MealSession.LUNCH, status = MealStatus.OFF, isAutoCarried = false)
        )
        assertTrue(dailyMealStatusRepository.findByUserIdAndDateAndSession(student.id, dayAfter, MealSession.LUNCH).isPresent)

        // Manager overrides for tomorrow -> dayAfter manual row must be deleted!
        mealService.managerOverrideMeal(
            managerEmail,
            ManagerMealOverrideRequest(memberId = membership.id, session = MealSession.LUNCH, status = MealStatus.ON, effectiveFrom = tomorrow)
        )
        assertFalse(dailyMealStatusRepository.findByUserIdAndDateAndSession(student.id, dayAfter, MealSession.LUNCH).isPresent, "Later rows must be cleaned")

        // Cutoff test: simulate after cutoff
        val cycleConfig = cycleConfigRepository.findByCycleId(cycle.id).orElseThrow()
        cycleConfig.lunchCutoff = "00:00" // Cutoff has passed
        cycleConfigRepository.save(cycleConfig)

        // Toggle OFF after cutoff -> creates pending tomorrow row
        val res1 = mealService.toggleMeal(studentEmail, ToggleMealRequest(session = MealSession.LUNCH, status = MealStatus.OFF))
        assertEquals(MealStatus.OFF, res1.pendingState)
        assertTrue(dailyMealStatusRepository.findByUserIdAndDateAndSession(student.id, tomorrow, MealSession.LUNCH).isPresent)

        // Toggle back to ON after cutoff -> removes pending tomorrow row!
        val res2 = mealService.toggleMeal(studentEmail, ToggleMealRequest(session = MealSession.LUNCH, status = MealStatus.ON))
        assertNull(res2.pendingState, "Toggling back to current state removes pending row")
        assertFalse(dailyMealStatusRepository.findByUserIdAndDateAndSession(student.id, tomorrow, MealSession.LUNCH).isPresent)
    }

    // SCENARIO 10: BDT 6,180 expense scenario gives sensible rate with all members counted; rate sanity guard
    @Test
    @Transactional
    fun `scenario 10 - 6180 BDT expense scenario calculates sensible rate and sanity guard works`() {
        val (mess, managerEmail, studentEmail) = createTestMessWithMembers("s10")
        val manager = userRepository.findByEmail(managerEmail).orElseThrow()
        val student = userRepository.findByEmail(studentEmail).orElseThrow()
        val cycle = diningCycleRepository.findFirstByMessIdAndStatus(mess.id, CycleStatus.ACTIVE).orElseThrow()

        // Backdate cycle start to 14 days ago to simulate Nov 3 -> Nov 16 elapsed period
        val cycleStart = LocalDate.now(dhakaZone).minusDays(13)
        cycle.startDate = cycleStart
        diningCycleRepository.save(cycle)

        val cycleConfig = cycleConfigRepository.findByCycleId(cycle.id).orElseThrow()
        cycleConfig.breakfastEnabled = false
        cycleConfigRepository.save(cycleConfig)

        val managerMembership = membershipRepository.findByMessIdAndUserId(mess.id, manager.id).orElseThrow()
        managerMembership.joinDate = cycleStart.atStartOfDay()
        membershipRepository.save(managerMembership)

        val studentMembership = membershipRepository.findByUserIdAndStatus(student.id, MembershipStatus.ACTIVE).orElseThrow()
        studentMembership.joinDate = cycleStart.atStartOfDay()
        membershipRepository.save(studentMembership)

        // Record BDT 6,180 expense
        expenseRepository.save(
            Expense(
                messId = mess.id,
                cycleId = cycle.id,
                recordedById = manager.id,
                category = ExpenseCategory.MEAL_VARIABLE,
                amount = BigDecimal("6180.00"),
                title = "Monthly Bazar Expenses",
                expenseDate = LocalDate.now(dhakaZone)
            )
        )

        val calc = cycleCalculationService.calculateAndSave(mess.id, isFinal = false, callerEmail = managerEmail)
        assertEquals(BigDecimal("56.00"), calc.totalCountedUnits.setScale(2, RoundingMode.HALF_UP), "Total units must be 56.00 (2 members * 14 days * 2 sessions)")
        assertEquals(0, BigDecimal("110.36").compareTo(calc.mealRate.setScale(2, RoundingMode.HALF_UP)), "Meal rate should be exactly 110.36 for 56 units")
        assertFalse(calc.isRateAnomalous, "Sanity guard must not trigger for valid 110.36 rate")
    }

    // SCENARIO 11: Authorization: cross-mess isolation; students cannot call manager override
    @Test
    @Transactional
    fun `scenario 11 - authorization checks cross mess and non manager rejection`() {
        val (messA, _, studentA) = createTestMessWithMembers("s11_a")
        val (messB, _, _) = createTestMessWithMembers("s11_b")

        val studentUserA = userRepository.findByEmail(studentA).orElseThrow()
        val membershipA = membershipRepository.findByUserIdAndStatus(studentUserA.id, MembershipStatus.ACTIVE).orElseThrow()

        // Student cannot call manager override
        val exStudent = assertThrows<ResponseStatusException> {
            mealService.managerOverrideMeal(
                studentA,
                ManagerMealOverrideRequest(memberId = membershipA.id, session = MealSession.LUNCH, status = MealStatus.OFF)
            )
        }
        assertEquals(org.springframework.http.HttpStatus.FORBIDDEN, exStudent.statusCode)

        // Manager of Mess B cannot override member in Mess A
        val (_, managerB, _) = createTestMessWithMembers("s11_b_mgr")
        val exCrossMess = assertThrows<ResponseStatusException> {
            mealService.managerOverrideMeal(
                managerB,
                ManagerMealOverrideRequest(memberId = membershipA.id, session = MealSession.LUNCH, status = MealStatus.OFF)
            )
        }
        assertEquals(org.springframework.http.HttpStatus.FORBIDDEN, exCrossMess.statusCode)
    }

    // SCENARIO 12: Carry-forward removed; finalize writes REFUND_DUE and DUES; manager settlement flow
    @Test
    @Transactional
    fun `scenario 12 - carry forward removed, finalize writes REFUND_DUE and DUES, settlement flow works`() {
        val (mess, managerEmail, studentEmail) = createTestMessWithMembers("s12")
        val student = userRepository.findByEmail(studentEmail).orElseThrow()
        val manager = userRepository.findByEmail(managerEmail).orElseThrow()
        val cycle = diningCycleRepository.findFirstByMessIdAndStatus(mess.id, CycleStatus.ACTIVE).orElseThrow()

        // Student deposits 5000 (will have positive surplus -> REFUND_DUE)
        depositRepository.save(
            Deposit(
                messId = mess.id,
                cycleId = cycle.id,
                userId = student.id,
                amount = BigDecimal("5000.00"),
                status = DepositStatus.APPROVED,
                depositDate = LocalDateTime.now(dhakaZone)
            )
        )

        // Expense = 500
        expenseRepository.save(
            Expense(
                messId = mess.id,
                cycleId = cycle.id,
                recordedById = manager.id,
                category = ExpenseCategory.MEAL_VARIABLE,
                amount = BigDecimal("500.00"),
                title = "Test Expense",
                expenseDate = LocalDate.now(dhakaZone)
            )
        )

        // Finalize cycle
        val calc = cycleCalculationService.calculateAndSave(mess.id, isFinal = true, callerEmail = managerEmail)
        assertTrue(calc.isFinal)

        // Student should have a REFUND_DUE ledger entry
        val pendingSettlements = cycleCalculationService.getPendingSettlements(mess.id, managerEmail)
        val studentRefund = pendingSettlements.firstOrNull { it.userId == student.id && it.entryType == LedgerEntryType.REFUND_DUE }
        assertNotNull(studentRefund, "Must generate REFUND_DUE for surplus")
        assertEquals("PENDING", studentRefund!!.status)

        // Manager settles the refund
        val settled = cycleCalculationService.settleRefund(studentRefund.id, managerEmail)
        assertEquals("SETTLED", settled.status)
        assertEquals(manager.id, settled.settledById)
        assertNotNull(settled.settledAt)

        // Manager who had 0 deposit has negative net balance -> DUES
        val managerDue = pendingSettlements.firstOrNull { it.userId == manager.id && it.entryType == LedgerEntryType.DUES }
        assertNotNull(managerDue, "Must generate DUES for negative balance")
        assertEquals("PENDING", managerDue!!.status)

        // Manager collects due
        val collected = cycleCalculationService.collectDue(managerDue.id, managerEmail)
        assertEquals("SETTLED", collected.status)
        assertEquals(manager.id, collected.settledById)
        assertNotNull(collected.settledAt)
    }
}
