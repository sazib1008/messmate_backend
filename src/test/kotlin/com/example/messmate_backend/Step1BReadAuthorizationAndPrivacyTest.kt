package com.example.messmate_backend

import com.example.messmate_backend.dto.*
import com.example.messmate_backend.entity.Deposit
import com.example.messmate_backend.entity.MessMembership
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
class Step1BReadAuthorizationAndPrivacyTest {

    @Autowired private lateinit var authService: AuthService
    @Autowired private lateinit var messService: MessService
    @Autowired private lateinit var menuService: MenuService
    @Autowired private lateinit var mealExportService: MealExportService
    @Autowired private lateinit var expenseService: ExpenseService
    @Autowired private lateinit var depositService: DepositService
    @Autowired private lateinit var cycleCalculationService: CycleCalculationService
    @Autowired private lateinit var chefService: ChefService
    @Autowired private lateinit var notificationService: NotificationService
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var membershipRepository: MessMembershipRepository
    @Autowired private lateinit var diningCycleRepository: DiningCycleRepository
    @Autowired private lateinit var depositRepository: DepositRepository
    @Autowired private lateinit var menuRepository: MenuRepository
    @Autowired private lateinit var deviceTokenRepository: DeviceTokenRepository

    private val dhakaZone = ZoneId.of("Asia/Dhaka")

    private fun createMessWithMember(prefix: String): Triple<MealDto, String, String> {
        val uid = UUID.randomUUID().toString().take(6)
        val mgrEmail = "${prefix}_mgr_$uid@univ.edu"
        val stdEmail = "${prefix}_std_$uid@univ.edu"

        authService.register(
            RegisterRequest(
                email = mgrEmail,
                password = "Password123!",
                fullName = "Mgr $prefix",
                phone = "+8801700000001",
                roomNumber = "101"
            )
        )
        authService.register(
            RegisterRequest(
                email = stdEmail,
                password = "Password123!",
                fullName = "Std $prefix",
                phone = "+8801700000002",
                roomNumber = "102"
            )
        )

        val mess = messService.createMess(
            mgrEmail,
            CreateMealRequest(name = "$prefix Mess $uid", targetActiveDays = 30)
        )
        val joinReq = messService.submitJoinRequest(stdEmail, SubmitJoinRequest(code = mess.code))
        messService.reviewJoinRequest(mess.id, joinReq.id, ReviewJoinRequest(approved = true), mgrEmail)

        return Triple(mess, mgrEmail, stdEmail)
    }

    @Test
    @Transactional
    fun `non-member gets 403 on all protected read endpoints and menu row is not lazily created`() {
        val (messA, _, studentAEmail) = createMessWithMember("s1b_nonmem")
        val uid = UUID.randomUUID().toString().take(6)
        val outsiderEmail = "outsider_$uid@univ.edu"
        authService.register(RegisterRequest(email = outsiderEmail, password = "Password123!", fullName = "Outsider", roomNumber = "999"))

        // Delete any pre-existing menu to verify non-member cannot lazily create one
        menuRepository.findFirstByMessIdAndIsActiveTrue(messA.id).ifPresent { menuRepository.delete(it) }
        menuRepository.flush()
        assertFalse(menuRepository.findFirstByMessIdAndIsActiveTrue(messA.id).isPresent)

        val studentA = userRepository.findByEmail(studentAEmail).orElseThrow()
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
        val today = LocalDate.now(dhakaZone)

        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { messService.getMealDetails(messA.id, outsiderEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { messService.getMembers(messA.id, outsiderEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { messService.getDiningConfig(messA.id, outsiderEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { menuService.getActiveWeeklyMenu(messA.id, outsiderEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { menuService.getTodayMenu(messA.id, outsiderEmail) }.statusCode)
        assertFalse(menuRepository.findFirstByMessIdAndIsActiveTrue(messA.id).isPresent, "Non-member must not trigger lazy Menu creation")

        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { mealExportService.getExportRows(messA.id, today, today, outsiderEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { mealExportService.exportToCsv(messA.id, today, today, outsiderEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { messService.listJoinRequests(messA.id, outsiderEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { expenseService.listExpenses(messA.id, outsiderEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { depositService.getDepositById(depositA.id, outsiderEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { cycleCalculationService.getActiveCycle(messA.id, outsiderEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { cycleCalculationService.calculateAndSave(messA.id, isFinal = false, callerEmail = outsiderEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { cycleCalculationService.getCycleHistory(messA.id, outsiderEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { cycleCalculationService.getPendingSettlements(messA.id, outsiderEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { chefService.getDailyHeadcount(messA.id, today, outsiderEmail) }.statusCode)
    }

    @Test
    @Transactional
    fun `LEFT member and former LEFT manager get 403 on all protected read endpoints`() {
        val (messA, ownerAEmail, studentAEmail) = createMessWithMember("s1b_left")
        val studentA = userRepository.findByEmail(studentAEmail).orElseThrow()
        val membershipA = membershipRepository.findByMessIdAndUserId(messA.id, studentA.id).orElseThrow()
        val cycleA = diningCycleRepository.findFirstByMessIdAndStatus(messA.id, CycleStatus.ACTIVE).orElseThrow()
        val depositA = depositRepository.save(
            Deposit(
                cycleId = cycleA.id,
                messId = messA.id,
                userId = studentA.id,
                amount = BigDecimal("500.00"),
                status = DepositStatus.APPROVED,
                depositDate = LocalDateTime.now(dhakaZone)
            )
        )

        // Simulate former manager who left (status = LEFT while role = MANAGER)
        membershipA.role = UserRole.MANAGER
        membershipA.status = MembershipStatus.LEFT
        membershipA.leaveDate = LocalDateTime.now(dhakaZone)
        membershipRepository.save(membershipA)

        val today = LocalDate.now(dhakaZone)

        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { messService.getMealDetails(messA.id, studentAEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { messService.getMembers(messA.id, studentAEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { messService.getDiningConfig(messA.id, studentAEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { menuService.getActiveWeeklyMenu(messA.id, studentAEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { menuService.getTodayMenu(messA.id, studentAEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { mealExportService.getExportRows(messA.id, today, today, studentAEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { messService.listJoinRequests(messA.id, studentAEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { expenseService.listExpenses(messA.id, studentAEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { depositService.getDepositById(depositA.id, studentAEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { cycleCalculationService.getActiveCycle(messA.id, studentAEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { cycleCalculationService.calculateAndSave(messA.id, isFinal = false, callerEmail = studentAEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { cycleCalculationService.getCycleHistory(messA.id, studentAEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { cycleCalculationService.getPendingSettlements(messA.id, studentAEmail) }.statusCode)
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { chefService.getDailyHeadcount(messA.id, today, studentAEmail) }.statusCode)
    }

    @Test
    @Transactional
    fun `member or manager of mess B cannot export or read config, details, members, or menus of mess A`() {
        val (messA, _, _) = createMessWithMember("s1b_cross_a")
        val (_, managerBEmail, studentBEmail) = createMessWithMember("s1b_cross_b")
        val today = LocalDate.now(dhakaZone)

        for (callerB in listOf(managerBEmail, studentBEmail)) {
            assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { messService.getMealDetails(messA.id, callerB) }.statusCode)
            assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { messService.getMembers(messA.id, callerB) }.statusCode)
            assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { messService.getDiningConfig(messA.id, callerB) }.statusCode)
            assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { menuService.getActiveWeeklyMenu(messA.id, callerB) }.statusCode)
            assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { menuService.getTodayMenu(messA.id, callerB) }.statusCode)
            assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { mealExportService.exportToCsv(messA.id, today, today, callerB) }.statusCode)
            assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> { chefService.getDailyHeadcount(messA.id, today, callerB) }.statusCode)
        }
    }

    @Test
    @Transactional
    fun `members list hides phone and email from plain student while manager sees full contact info`() {
        val (messA, ownerAEmail, studentAEmail) = createMessWithMember("s1b_pii")
        val ownerA = userRepository.findByEmail(ownerAEmail).orElseThrow()
        val studentA = userRepository.findByEmail(studentAEmail).orElseThrow()

        // Plain student sees null email & phone for other members, retains own contact info
        val studentView = messService.getMembers(messA.id, studentAEmail)
        val ownerRowForStudent = studentView.first { it["userId"] == ownerA.id }
        val selfRowForStudent = studentView.first { it["userId"] == studentA.id }
        assertNull(ownerRowForStudent["email"], "Student must not see other member's email")
        assertNull(ownerRowForStudent["phone"], "Student must not see other member's phone")
        assertEquals(studentA.email, selfRowForStudent["email"], "Student may see own email")
        assertEquals(studentA.phone, selfRowForStudent["phone"], "Student may see own phone")

        // Manager/Owner sees full email & phone for all members
        val managerView = messService.getMembers(messA.id, ownerAEmail)
        val studentRowForManager = managerView.first { it["userId"] == studentA.id }
        assertEquals(studentA.email, studentRowForManager["email"])
        assertEquals(studentA.phone, studentRowForManager["phone"])

        // Export also hides other members' emails from plain students
        val today = LocalDate.now(dhakaZone)
        val studentExport = mealExportService.getExportRows(messA.id, today, today, studentAEmail)
        assertTrue(studentExport.filter { it.studentName == ownerA.fullName }.all { it.studentEmail.isEmpty() })
        val managerExport = mealExportService.getExportRows(messA.id, today, today, ownerAEmail)
        assertTrue(managerExport.any { it.studentEmail == studentA.email })
    }

    @Test
    @Transactional
    fun `chef headcount requires active CHEF or manager role in that mess`() {
        val (messA, ownerAEmail, studentAEmail) = createMessWithMember("s1b_chef")
        val uid = UUID.randomUUID().toString().take(6)
        val chefEmail = "chef_s1b_$uid@univ.edu"
        authService.register(RegisterRequest(email = chefEmail, password = "Password123!", fullName = "Chef A", roomNumber = "C1"))
        val chefUser = userRepository.findByEmail(chefEmail).orElseThrow()
        membershipRepository.save(
            MessMembership(messId = messA.id, userId = chefUser.id, role = UserRole.CHEF, status = MembershipStatus.ACTIVE)
        )

        val today = LocalDate.now(dhakaZone)

        // Plain student in messA gets 403
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ResponseStatusException> {
            chefService.getDailyHeadcount(messA.id, today, studentAEmail)
        }.statusCode)

        // Active CHEF and OWNER in messA succeed
        assertEquals(messA.id, chefService.getDailyHeadcount(messA.id, today, chefEmail).messId)
        assertEquals(messA.id, chefService.getDailyHeadcount(messA.id, today, ownerAEmail).messId)
    }

    @Test
    @Transactional
    fun `device token of user X cannot be deleted by user Y, returns 404 when missing, and owner can delete`() {
        val uid = UUID.randomUUID().toString().take(6)
        val userXEmail = "tok_x_$uid@univ.edu"
        val userYEmail = "tok_y_$uid@univ.edu"
        authService.register(RegisterRequest(email = userXEmail, password = "Password123!", fullName = "User X", roomNumber = "1"))
        authService.register(RegisterRequest(email = userYEmail, password = "Password123!", fullName = "User Y", roomNumber = "2"))

        val tokenX = "fcm_token_x_$uid"
        notificationService.registerDeviceToken(userXEmail, DeviceTokenRegistrationDto(token = tokenX, platform = "ANDROID"))
        assertTrue(deviceTokenRepository.findByToken(tokenX).isPresent)

        // User Y cannot delete User X's token -> 403 and token remains
        val forbiddenEx = assertThrows<ResponseStatusException> {
            notificationService.unregisterDeviceToken(tokenX, userYEmail)
        }
        assertEquals(HttpStatus.FORBIDDEN, forbiddenEx.statusCode)
        assertTrue(deviceTokenRepository.findByToken(tokenX).isPresent, "Token must remain after unauthorized delete attempt")

        // Deleting non-existent token -> 404
        val notFoundEx = assertThrows<ResponseStatusException> {
            notificationService.unregisterDeviceToken("nonexistent_token_$uid", userXEmail)
        }
        assertEquals(HttpStatus.NOT_FOUND, notFoundEx.statusCode)

        // User X deletes their own token -> succeeds
        notificationService.unregisterDeviceToken(tokenX, userXEmail)
        assertFalse(deviceTokenRepository.findByToken(tokenX).isPresent)
    }

    @Test
    @Transactional
    fun `existing active member and manager happy paths still work for every read endpoint`() {
        val (messA, ownerAEmail, studentAEmail) = createMessWithMember("s1b_happy")
        val studentA = userRepository.findByEmail(studentAEmail).orElseThrow()
        val cycleA = diningCycleRepository.findFirstByMessIdAndStatus(messA.id, CycleStatus.ACTIVE).orElseThrow()
        val depositA = depositRepository.save(
            Deposit(
                cycleId = cycleA.id,
                messId = messA.id,
                userId = studentA.id,
                amount = BigDecimal("1200.00"),
                status = DepositStatus.APPROVED,
                depositDate = LocalDateTime.now(dhakaZone)
            )
        )
        val today = LocalDate.now(dhakaZone)

        // Active student happy paths
        assertEquals(messA.id, messService.getMealDetails(messA.id, studentAEmail).id)
        assertEquals(2, messService.getMembers(messA.id, studentAEmail).size)
        assertNotNull(messService.getDiningConfig(messA.id, studentAEmail))
        assertNotNull(menuService.getActiveWeeklyMenu(messA.id, studentAEmail))
        assertNotNull(menuService.getTodayMenu(messA.id, studentAEmail))
        assertTrue(mealExportService.exportToCsv(messA.id, today, today, studentAEmail).contains("Date,Session"))
        assertNotNull(expenseService.listExpenses(messA.id, studentAEmail))
        assertEquals(depositA.id, depositService.getDepositById(depositA.id, studentAEmail).id)
        assertEquals(cycleA.id, cycleCalculationService.getActiveCycle(messA.id, studentAEmail).id)
        assertNotNull(cycleCalculationService.calculateAndSave(messA.id, isFinal = false, callerEmail = studentAEmail))
        assertEquals(1, cycleCalculationService.getCycleHistory(messA.id, studentAEmail).size)

        // Active manager happy paths
        assertNotNull(messService.listJoinRequests(messA.id, ownerAEmail))
        assertNotNull(cycleCalculationService.getPendingSettlements(messA.id, ownerAEmail))
        assertEquals(messA.id, chefService.getDailyHeadcount(messA.id, today, ownerAEmail).messId)
    }
}
