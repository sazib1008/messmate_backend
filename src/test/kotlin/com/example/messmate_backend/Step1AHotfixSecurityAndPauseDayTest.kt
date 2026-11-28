package com.example.messmate_backend

import com.example.messmate_backend.dto.*
import com.example.messmate_backend.entity.Deposit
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
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

@SpringBootTest
class Step1AHotfixSecurityAndPauseDayTest {

    @Autowired private lateinit var authService: AuthService
    @Autowired private lateinit var messService: MessService
    @Autowired private lateinit var cycleCalculationService: CycleCalculationService
    @Autowired private lateinit var menuService: MenuService
    @Autowired private lateinit var depositService: DepositService
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var membershipRepository: MessMembershipRepository
    @Autowired private lateinit var diningCycleRepository: DiningCycleRepository
    @Autowired private lateinit var depositRepository: DepositRepository

    private val dhakaZone = ZoneId.of("Asia/Dhaka")

    private fun createMessWithMember(prefix: String): Triple<MealDto, String, String> {
        val uid = UUID.randomUUID().toString().take(6)
        val mgrEmail = "${prefix}_mgr_$uid@univ.edu"
        val stdEmail = "${prefix}_std_$uid@univ.edu"

        authService.register(RegisterRequest(email = mgrEmail, password = "Password123!", fullName = "Mgr $prefix", roomNumber = "101"))
        authService.register(RegisterRequest(email = stdEmail, password = "Password123!", fullName = "Std $prefix", roomNumber = "102"))

        val mess = messService.createMess(
            mgrEmail,
            CreateMealRequest(name = "$prefix Mess $uid", targetActiveDays = 30)
        )
        val joinReq = messService.submitJoinRequest(stdEmail, SubmitJoinRequest(code = mess.code))
        messService.reviewJoinRequest(mess.id, joinReq.id, ReviewJoinRequest(approved = true), mgrEmail)

        return Triple(mess, mgrEmail, stdEmail)
    }

    // =========================================================================
    // TASK 1: CROSS-MESS & INACTIVE-MANAGER AUTHORIZATION TESTS
    // =========================================================================

    @Test
    @Transactional
    fun `manager of mess B gets 403 on mess A for updateMemberRole, updateMemberRoom, and removeMember`() {
        val (messA, _, studentAEmail) = createMessWithMember("cm_a")
        val (_, managerBEmail, _) = createMessWithMember("cm_b")

        val studentA = userRepository.findByEmail(studentAEmail).orElseThrow()
        val membershipA = membershipRepository.findByMessIdAndUserId(messA.id, studentA.id).orElseThrow()

        // 1. Cross-mess updateMemberRole -> 403
        val roleEx = assertThrows<ResponseStatusException> {
            messService.updateMemberRole(messA.id, membershipA.id, UserRole.MANAGER, managerBEmail)
        }
        assertEquals(HttpStatus.FORBIDDEN, roleEx.statusCode)
        assertEquals(UserRole.MEMBER, membershipRepository.findById(membershipA.id).orElseThrow().role)

        // 2. Cross-mess updateMemberRoom -> 403
        val roomEx = assertThrows<ResponseStatusException> {
            messService.updateMemberRoom(messA.id, membershipA.id, "999", managerBEmail)
        }
        assertEquals(HttpStatus.FORBIDDEN, roomEx.statusCode)
        assertEquals("102", userRepository.findById(studentA.id).orElseThrow().roomNumber)

        // 3. Cross-mess removeMember -> 403
        val removeEx = assertThrows<ResponseStatusException> {
            messService.removeMember(messA.id, membershipA.id, managerBEmail)
        }
        assertEquals(HttpStatus.FORBIDDEN, removeEx.statusCode)
        assertEquals(MembershipStatus.ACTIVE, membershipRepository.findById(membershipA.id).orElseThrow().status)
    }

    @Test
    @Transactional
    fun `student in mess A gets 403 for updateMemberRole, updateMemberRoom, and removeMember`() {
        val (messA, _, studentAEmail) = createMessWithMember("std_a")
        val studentA = userRepository.findByEmail(studentAEmail).orElseThrow()
        val membershipA = membershipRepository.findByMessIdAndUserId(messA.id, studentA.id).orElseThrow()

        assertEquals(
            HttpStatus.FORBIDDEN,
            assertThrows<ResponseStatusException> {
                messService.updateMemberRole(messA.id, membershipA.id, UserRole.MANAGER, studentAEmail)
            }.statusCode
        )
        assertEquals(
            HttpStatus.FORBIDDEN,
            assertThrows<ResponseStatusException> {
                messService.updateMemberRoom(messA.id, membershipA.id, "505", studentAEmail)
            }.statusCode
        )
        assertEquals(
            HttpStatus.FORBIDDEN,
            assertThrows<ResponseStatusException> {
                messService.removeMember(messA.id, membershipA.id, studentAEmail)
            }.statusCode
        )
    }

    @Test
    @Transactional
    fun `former LEFT manager gets 403 on all protected mess mutations`() {
        val (messA, ownerAEmail, studentAEmail) = createMessWithMember("left_a")
        val uid = UUID.randomUUID().toString().take(6)
        val formerMgrEmail = "former_mgr_$uid@univ.edu"
        val applicantEmail = "applicant_$uid@univ.edu"

        authService.register(RegisterRequest(email = formerMgrEmail, password = "Password123!", fullName = "Former Mgr", roomNumber = "103"))
        authService.register(RegisterRequest(email = applicantEmail, password = "Password123!", fullName = "Applicant", roomNumber = "104"))

        // Add formerMgr as MANAGER, then remove them (status = LEFT)
        val joinMgr = messService.submitJoinRequest(formerMgrEmail, SubmitJoinRequest(code = messA.code))
        messService.reviewJoinRequest(messA.id, joinMgr.id, ReviewJoinRequest(approved = true), ownerAEmail)
        val formerMgrUser = userRepository.findByEmail(formerMgrEmail).orElseThrow()
        val formerMgrMem = membershipRepository.findByMessIdAndUserId(messA.id, formerMgrUser.id).orElseThrow()
        messService.updateMemberRole(messA.id, formerMgrMem.id, UserRole.MANAGER, ownerAEmail)
        messService.removeMember(messA.id, formerMgrMem.id, ownerAEmail)

        val studentA = userRepository.findByEmail(studentAEmail).orElseThrow()
        val membershipA = membershipRepository.findByMessIdAndUserId(messA.id, studentA.id).orElseThrow()
        val pendingJoin = messService.submitJoinRequest(applicantEmail, SubmitJoinRequest(code = messA.code))
        val cycleA = diningCycleRepository.findFirstByMessIdAndStatus(messA.id, CycleStatus.ACTIVE).orElseThrow()
        val depositA = depositRepository.save(
            Deposit(
                cycleId = cycleA.id,
                messId = messA.id,
                userId = studentA.id,
                amount = BigDecimal("1000.00"),
                status = DepositStatus.PENDING,
                depositDate = LocalDateTime.now(dhakaZone)
            )
        )
        val menuItemA = menuService.createMenuItem(
            messId = messA.id, dayOfWeek = 1, session = MealSession.LUNCH,
            itemName = "Chicken Curry", description = null, category = "Main", dietaryTags = emptyList(),
            callerEmail = ownerAEmail
        )

        // All mutations by former (LEFT) manager must return 403
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> {
            messService.updateMemberRole(messA.id, membershipA.id, UserRole.CHEF, formerMgrEmail)
        }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> {
            messService.updateMemberRoom(messA.id, membershipA.id, "777", formerMgrEmail)
        }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> {
            messService.removeMember(messA.id, membershipA.id, formerMgrEmail)
        }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> {
            messService.reviewJoinRequest(messA.id, pendingJoin.id, ReviewJoinRequest(approved = true), formerMgrEmail)
        }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> {
            cycleCalculationService.pauseDay(PauseDayRequest(messA.id, LocalDate.now(dhakaZone).plusDays(1), null, "Test"), formerMgrEmail)
        }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> {
            menuService.createMenuItem(messA.id, 2, MealSession.LUNCH, "Fish", null, "Main", emptyList(), formerMgrEmail)
        }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> {
            menuService.deleteMenuItem(menuItemA.id, formerMgrEmail)
        }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> {
            depositService.reviewDeposit(depositA.id, formerMgrEmail, ReviewDepositRequest(approved = true))
        }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> {
            depositService.updateDeposit(depositA.id, formerMgrEmail, UpdateDepositRequest(notes = "Tamper"))
        }.statusCode)
    }

    @Test
    @Transactional
    fun `manager of mess B gets 403 on mess A for pauseDay, menu mutations, and deposit review`() {
        val (messA, ownerAEmail, studentAEmail) = createMessWithMember("cm2_a")
        val (_, managerBEmail, _) = createMessWithMember("cm2_b")

        val studentA = userRepository.findByEmail(studentAEmail).orElseThrow()
        val cycleA = diningCycleRepository.findFirstByMessIdAndStatus(messA.id, CycleStatus.ACTIVE).orElseThrow()
        val depositA = depositRepository.save(
            Deposit(
                cycleId = cycleA.id,
                messId = messA.id,
                userId = studentA.id,
                amount = BigDecimal("1500.00"),
                status = DepositStatus.PENDING,
                depositDate = LocalDateTime.now(dhakaZone)
            )
        )
        val menuItemA = menuService.createMenuItem(
            messId = messA.id, dayOfWeek = 1, session = MealSession.LUNCH,
            itemName = "Beef Curry", description = null, category = "Main", dietaryTags = emptyList(),
            callerEmail = ownerAEmail
        )

        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> {
            cycleCalculationService.pauseDay(PauseDayRequest(messA.id, LocalDate.now(dhakaZone).plusDays(1), null, "Cross"), managerBEmail)
        }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> {
            menuService.createMenuItem(messA.id, 3, MealSession.LUNCH, "Dal", null, "Main", emptyList(), managerBEmail)
        }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> {
            menuService.deleteMenuItem(menuItemA.id, managerBEmail)
        }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> {
            depositService.reviewDeposit(depositA.id, managerBEmail, ReviewDepositRequest(approved = true))
        }.statusCode)
    }

    // =========================================================================
    // TASK 2: PAUSE DAY DATE VALIDATION (ASIA/DHAKA)
    // =========================================================================

    @Test
    @Transactional
    fun `pauseDay rejects past date with 400`() {
        val (mess, managerEmail, _) = createMessWithMember("pd_past")
        val yesterday = LocalDate.now(dhakaZone).minusDays(1)

        val ex = assertThrows<ResponseStatusException> {
            cycleCalculationService.pauseDay(
                PauseDayRequest(messId = mess.id, pausedDate = yesterday, session = null, reason = "Retroactive"),
                callerEmail = managerEmail
            )
        }
        assertEquals(HttpStatus.BAD_REQUEST, ex.statusCode)
        assertTrue(ex.reason?.contains("previous day") == true)
    }

    @Test
    @Transactional
    fun `pauseDay rejects today (Asia Dhaka) with 400`() {
        val (mess, managerEmail, _) = createMessWithMember("pd_today")
        val today = LocalDate.now(dhakaZone)

        val ex = assertThrows<ResponseStatusException> {
            cycleCalculationService.pauseDay(
                PauseDayRequest(messId = mess.id, pausedDate = today, session = null, reason = "Same day"),
                callerEmail = managerEmail
            )
        }
        assertEquals(HttpStatus.BAD_REQUEST, ex.statusCode)
        assertTrue(ex.reason?.contains("Today") == true)
    }

    @Test
    @Transactional
    fun `pauseDay accepts tomorrow within active cycle`() {
        val (mess, managerEmail, _) = createMessWithMember("pd_tom")
        val tomorrow = LocalDate.now(dhakaZone).plusDays(1)

        val updated = cycleCalculationService.pauseDay(
            PauseDayRequest(messId = mess.id, pausedDate = tomorrow, session = null, reason = "Campus Holiday"),
            callerEmail = managerEmail
        )
        assertTrue(updated.pausedDays.any { it.date == tomorrow && it.reason == "Campus Holiday" })
    }

    @Test
    @Transactional
    fun `pauseDay rejects date after cycle scheduled end date with 400`() {
        val (mess, managerEmail, _) = createMessWithMember("pd_after")
        val activeCycle = cycleCalculationService.getActiveCycle(mess.id, managerEmail)
        val afterScheduledEnd = activeCycle.scheduledEndDate.plusDays(1)

        val ex = assertThrows<ResponseStatusException> {
            cycleCalculationService.pauseDay(
                PauseDayRequest(messId = mess.id, pausedDate = afterScheduledEnd, session = null, reason = "Too far"),
                callerEmail = managerEmail
            )
        }
        assertEquals(HttpStatus.BAD_REQUEST, ex.statusCode)
        assertTrue(ex.reason?.contains("within the active cycle") == true)
    }
}
