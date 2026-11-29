package com.example.messmate_backend

import com.example.messmate_backend.dto.*
import com.example.messmate_backend.model.enums.*
import com.example.messmate_backend.repository.*
import com.example.messmate_backend.service.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpStatus
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@SpringBootTest
class Step3TermLifecycleAndTrustRulesTest {

    @Autowired private lateinit var authService: AuthService
    @Autowired private lateinit var messService: MessService
    @Autowired private lateinit var messPhaseService: MessPhaseService
    @Autowired private lateinit var expenseService: ExpenseService
    @Autowired private lateinit var depositService: DepositService
    @Autowired private lateinit var mealService: MealService
    @Autowired private lateinit var cycleCalculationService: CycleCalculationService
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var messRepository: MessRepository
    @Autowired private lateinit var membershipRepository: MessMembershipRepository
    @Autowired private lateinit var diningCycleRepository: DiningCycleRepository

    private val dhakaZone = ZoneId.of("Asia/Dhaka")

    private fun registerUser(prefix: String): String {
        val email = "${prefix}_${UUID.randomUUID().toString().take(8)}@test.com"
        authService.register(RegisterRequest(email = email, password = "Password123!", fullName = "User $prefix", roomNumber = "101"))
        return email
    }

    @Test
    @Transactional
    fun `SETUP phase allows deposits, meal toggle from startDate, config edits, 2nd manager nomination, and blocks expenses`() {
        val ownerEmail = registerUser("setup_owner")
        val member1Email = registerUser("setup_m1")
        val member2Email = registerUser("setup_m2")
        val member3Email = registerUser("setup_m3")

        val today = LocalDate.now(dhakaZone)
        val startDate = today.plusDays(3)

        val mess = messService.createMess(ownerEmail, CreateMealRequest(name = "Setup Mess", startDate = startDate))
        assertEquals(MessPhase.SETUP, messPhaseService.getPhase(mess.id))
        assertEquals(MessPhase.SETUP, mess.messPhase)
        assertEquals(startDate, mess.startDate)
        assertEquals(startDate.plusDays(29), mess.endDate)
        assertEquals(startDate.plusDays(30), mess.passiveStartDate)
        assertNull(mess.previousMessId)

        val ownerAuth = authService.getCurrentUser(ownerEmail)
        assertEquals(MessPhase.SETUP, ownerAuth.activeMembership?.messPhase)
        assertEquals(startDate, ownerAuth.activeMembership?.startDate)
        assertEquals(startDate.plusDays(30), ownerAuth.activeMembership?.passiveStartDate)

        val activeCycle = cycleCalculationService.getActiveCycle(mess.id, ownerEmail)
        assertEquals(MessPhase.SETUP, activeCycle.messPhase)
        assertEquals(startDate.plusDays(30), activeCycle.passiveStartDate)

        // Join 3 members in SETUP
        for (email in listOf(member1Email, member2Email, member3Email)) {
            val req = messService.submitJoinRequest(email, SubmitJoinRequest(code = mess.code))
            messService.reviewJoinRequest(mess.id, req.id, ReviewJoinRequest(approved = true), ownerEmail)
        }

        val m1User = userRepository.findByEmail(member1Email).orElseThrow()
        val m2User = userRepository.findByEmail(member2Email).orElseThrow()
        val m3User = userRepository.findByEmail(member3Email).orElseThrow()
        val m1Mem = membershipRepository.findByMessIdAndUserId(mess.id, m1User.id).orElseThrow()
        val m2Mem = membershipRepository.findByMessIdAndUserId(mess.id, m2User.id).orElseThrow()
        val m3Mem = membershipRepository.findByMessIdAndUserId(mess.id, m3User.id).orElseThrow()

        // Join date in SETUP equals startDate
        assertEquals(startDate, m1Mem.joinDate.toLocalDate())

        // Expenses are blocked in SETUP
        val expEx = assertThrows<ResponseStatusException> {
            expenseService.createExpense(
                ownerEmail,
                CreateExpenseRequest(ExpenseCategory.MEAL_VARIABLE, "Rice", BigDecimal("500.00"), today)
            )
        }
        assertEquals(HttpStatus.BAD_REQUEST, expEx.statusCode)

        // Deposits are allowed in SETUP
        val dep = depositService.submitDeposit(
            member1Email,
            CreateDepositRequest(amount = BigDecimal("1000.00"), paymentMethod = PaymentMethod.CASH)
        )
        assertEquals(DepositStatus.PENDING, dep.status)

        // Meal toggle in SETUP applies from startDate (no cutoff)
        val toggle = mealService.toggleMeal(member1Email, ToggleMealRequest(session = MealSession.LUNCH, status = MealStatus.OFF))
        assertEquals(startDate, toggle.effectiveFrom)

        // Owner nominates 1 second manager in SETUP
        val nominated = messService.nominateSecondManager(mess.id, m1Mem.id, ownerEmail)
        assertEquals("MANAGER", nominated["role"])

        // Nominating a 3rd manager fails
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows<ResponseStatusException> {
            messService.nominateSecondManager(mess.id, m2Mem.id, ownerEmail)
        }.statusCode)

        // Assigning CHEF is allowed in SETUP
        val chefRes = messService.updateMemberRole(mess.id, m3Mem.id, UserRole.CHEF, ownerEmail)
        assertEquals("CHEF", chefRes["role"])
    }

    @Test
    @Transactional
    fun `ACTIVE phase locks weights, blocks 2nd manager nomination, blocks mid-cycle CHEF, and removeMember takes effect tomorrow`() {
        val ownerEmail = registerUser("act_owner")
        val memberEmail = registerUser("act_mem")
        val today = LocalDate.now(dhakaZone)

        val mess = messService.createMess(ownerEmail, CreateMealRequest(name = "Active Mess", startDate = today))
        assertEquals(MessPhase.ACTIVE, messPhaseService.getPhase(mess.id))

        val req = messService.submitJoinRequest(memberEmail, SubmitJoinRequest(code = mess.code))
        messService.reviewJoinRequest(mess.id, req.id, ReviewJoinRequest(approved = true), ownerEmail)

        val memUser = userRepository.findByEmail(memberEmail).orElseThrow()
        val mem = membershipRepository.findByMessIdAndUserId(mess.id, memUser.id).orElseThrow()

        // Config weights locked in ACTIVE
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows<ResponseStatusException> {
            messService.updateDiningConfig(
                mess.id,
                listOf(SessionConfigDto(session = MealSession.LUNCH, isEnabled = true, unitValue = BigDecimal("2.00"), cutoffTime = "12:00")),
                ownerEmail
            )
        }.statusCode)

        // Cannot nominate 2nd manager in ACTIVE
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows<ResponseStatusException> {
            messService.nominateSecondManager(mess.id, mem.id, ownerEmail)
        }.statusCode)

        // Cannot assign CHEF mid-cycle in ACTIVE
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows<ResponseStatusException> {
            messService.updateMemberRole(mess.id, mem.id, UserRole.CHEF, ownerEmail)
        }.statusCode)

        // Remove member takes effect tomorrow (leaveDate = today, today's meals intact)
        val removed = messService.removeMember(mess.id, mem.id, ownerEmail, "Moving out")
        assertEquals(today.plusDays(1), removed["effectiveFrom"])
        val reloaded = membershipRepository.findById(mem.id).orElseThrow()
        assertEquals(today, reloaded.leaveDate?.toLocalDate())
    }

    @Test
    @Transactional
    fun `2-continuous-meal lifecycle allows joining Mess 2 on last day of Mess 1 and blocks operations in PASSIVE`() {
        val ownerEmail = registerUser("c1_owner")
        val today = LocalDate.now(dhakaZone)

        // Create Mess 1 starting today (not last day)
        val mess1 = messService.createMess(ownerEmail, CreateMealRequest(name = "Mess Term 1", startDate = today))

        // Mid-cycle: cannot create Mess 2
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows<ResponseStatusException> {
            messService.createMess(ownerEmail, CreateMealRequest(name = "Mess Term 2", startDate = today))
        }.statusCode)

        // Move Mess 1's startDate so today == 30th active day (last day of Mess 1)
        val cycle1 = diningCycleRepository.findFirstByMessIdAndStatus(mess1.id, CycleStatus.ACTIVE).orElseThrow()
        cycle1.startDate = today.minusDays(29)
        cycle1.scheduledEndDate = today
        diningCycleRepository.save(cycle1)
        assertEquals(MessPhase.ACTIVE, messPhaseService.getPhase(mess1.id))

        // On last day of Mess 1: creating Mess 2 with previousMessId is ALLOWED, and joinDate = tomorrow (mess1.endDate + 1)
        val mess2 = messService.createMess(
            ownerEmail,
            CreateMealRequest(name = "Mess Term 2", startDate = today, previousMessId = mess1.id)
        )
        assertEquals(mess1.id, mess2.previousMessId)
        val savedMess2 = messRepository.findById(mess2.id).orElseThrow()
        assertEquals(mess1.id, savedMess2.previousMessId)

        val ownerUser = userRepository.findByEmail(ownerEmail).orElseThrow()
        val mess2Membership = membershipRepository.findByMessIdAndUserId(mess2.id, ownerUser.id).orElseThrow()
        assertEquals(today.plusDays(1), mess2Membership.joinDate.toLocalDate())

        // Move Mess 1 to PASSIVE (endDate = yesterday) -> all mutations blocked in PASSIVE
        cycle1.startDate = today.minusDays(30)
        cycle1.scheduledEndDate = today.minusDays(1)
        diningCycleRepository.save(cycle1)
        assertEquals(MessPhase.PASSIVE, messPhaseService.getPhase(mess1.id))

        assertEquals(HttpStatus.BAD_REQUEST, assertThrows<ResponseStatusException> {
            cycleCalculationService.pauseDay(PauseDayRequest(mess1.id, today.plusDays(1), null, "Test"), ownerEmail)
        }.statusCode)
    }
}
