package com.example.messmate_backend.service

import com.example.messmate_backend.dto.*
import com.example.messmate_backend.entity.*
import com.example.messmate_backend.model.enums.*
import com.example.messmate_backend.repository.*
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal
import java.security.SecureRandom
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

@Service
class MessService(
    private val messRepository: MessRepository,
    private val membershipRepository: MessMembershipRepository,
    private val userRepository: UserRepository,
    private val diningConfigRepository: DiningConfigurationRepository,
    private val sessionConfigRepository: MealSessionConfigRepository,
    private val diningCycleRepository: DiningCycleRepository,
    private val cycleConfigRepository: CycleConfigurationRepository,
    private val joinRequestRepository: MealJoinRequestRepository,
    private val menuService: MenuService,
    private val notificationService: NotificationService,
    private val messAuthService: MessAuthorizationService,
    private val messPhaseService: MessPhaseService,
    private val depositRepository: DepositRepository
) {

    private val dhakaZone = ZoneId.of("Asia/Dhaka")
    private val random = SecureRandom()
    private val codeAlphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"

    private fun generateUniqueMealCode(): String {
        for (i in 0 until 50) {
            val suffix = (1..8).map { codeAlphabet[random.nextInt(codeAlphabet.length)] }.joinToString("")
            val candidate = "MM$suffix"
            if (!messRepository.existsByCode(candidate)) {
                return candidate
            }
        }
        throw ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to generate unique meal code after 50 attempts")
    }

    @Transactional
    fun createMess(userEmail: String, request: CreateMealRequest): MealDto {
        val user = userRepository.findByEmail(userEmail)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "User not found") }

        val today = LocalDate.now(dhakaZone)
        val requestedStartDate = request.startDate ?: today
        if (requestedStartDate.isBefore(today)) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Mess start date cannot be in the past.")
        }

        // Domain Rule: At most 1 SETUP-or-ACTIVE mess at a time (last-day join/create shifts joinDate to next day)
        val effectiveJoinDate = messPhaseService.resolveJoinEligibility(user.id, requestedStartDate, membershipRepository)

        val code = generateUniqueMealCode()

        val meal = Mess(
            name = request.name.trim(),
            code = code,
            address = request.address?.trim(),
            createdById = user.id,
            previousMessId = request.previousMessId?.takeIf { it.isNotBlank() }
        )
        val savedMeal = messRepository.save(meal)

        // 1. Assign creator as MEAL_OWNER (UserRole.OWNER)
        val membership = MessMembership(
            messId = savedMeal.id,
            userId = user.id,
            role = UserRole.OWNER,
            status = MembershipStatus.ACTIVE,
            joinDate = effectiveJoinDate.atStartOfDay()
        )
        membershipRepository.save(membership)

        // 2. Initialize default dining configuration
        val diningConfig = DiningConfiguration(
            messId = savedMeal.id,
            defaultCarryForward = false,
            defaultBreakfastOn = request.breakfastEnabled,
            defaultLunchOn = request.lunchEnabled,
            defaultDinnerOn = request.dinnerEnabled,
            currency = request.currency
        )
        val savedConfig = diningConfigRepository.save(diningConfig)

        // 3. Initialize default session configs
        sessionConfigRepository.saveAll(
            listOf(
                MealSessionConfig(
                    diningConfigId = savedConfig.id,
                    session = MealSession.BREAKFAST,
                    unitValue = request.breakfastMultiplier,
                    cutoffTime = request.breakfastCutoff,
                    isEnabled = request.breakfastEnabled,
                    servingStartTime = request.breakfastServingStartTime ?: "07:30",
                    servingEndTime = request.breakfastServingEndTime ?: "09:30"
                ),
                MealSessionConfig(
                    diningConfigId = savedConfig.id,
                    session = MealSession.LUNCH,
                    unitValue = request.lunchMultiplier,
                    cutoffTime = request.lunchCutoff,
                    isEnabled = request.lunchEnabled,
                    servingStartTime = request.lunchServingStartTime ?: "13:00",
                    servingEndTime = request.lunchServingEndTime ?: "14:30"
                ),
                MealSessionConfig(
                    diningConfigId = savedConfig.id,
                    session = MealSession.DINNER,
                    unitValue = request.dinnerMultiplier,
                    cutoffTime = request.dinnerCutoff,
                    isEnabled = request.dinnerEnabled,
                    servingStartTime = request.dinnerServingStartTime ?: "20:30",
                    servingEndTime = request.dinnerServingEndTime ?: "22:00"
                )
            )
        )

        // 4. Initialize Initial Meal Cycle (Cycle #1)
        val cycleEndDate = com.example.messmate_backend.engine.CycleTimeline(
            startDate = requestedStartDate,
            targetActiveDays = request.targetActiveDays
        ).calculateScheduledEndDate()
        val cycle = DiningCycle(
            messId = savedMeal.id,
            cycleNumber = 1,
            startDate = requestedStartDate,
            targetActiveDays = request.targetActiveDays,
            countedActiveDays = 0,
            scheduledEndDate = cycleEndDate,
            status = CycleStatus.ACTIVE
        )
        val savedCycle = diningCycleRepository.save(cycle)

        // 5. Snapshot Cycle Configuration for Cycle #1
        val cycleConfig = CycleConfiguration(
            cycleId = savedCycle.id,
            messId = savedMeal.id,
            currency = request.currency,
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
            targetActiveDays = request.targetActiveDays
        )
        cycleConfigRepository.save(cycleConfig)

        val computedPhase = MessPhaseService.computeMessPhase(today, savedCycle.startDate, savedCycle.scheduledEndDate)
        return MealDto(
            id = savedMeal.id,
            name = savedMeal.name,
            code = savedMeal.code,
            address = savedMeal.address,
            createdById = savedMeal.createdById,
            memberCount = 1,
            currentCycleNumber = 1,
            currentCycleStatus = CycleStatus.ACTIVE.name,
            messPhase = computedPhase,
            startDate = savedCycle.startDate,
            endDate = savedCycle.scheduledEndDate,
            passiveStartDate = savedCycle.scheduledEndDate.plusDays(1),
            previousMessId = savedMeal.previousMessId
        )
    }

    @Transactional(readOnly = true)
    fun verifyMealCode(code: String): MealCodeVerificationResponse {
        val cleanCode = code.trim().uppercase()
        val meal = messRepository.findByCode(cleanCode)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "No Meal found with code: $cleanCode") }

        return MealCodeVerificationResponse(
            mealId = meal.id,
            name = meal.name,
            code = meal.code,
            valid = true
        )
    }

    @Transactional
    fun submitJoinRequest(userEmail: String, request: SubmitJoinRequest): MealJoinRequestDto {
        val user = userRepository.findByEmail(userEmail)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "User not found") }

        val cleanCode = request.code.trim().uppercase()
        val meal = messRepository.findByCode(cleanCode)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Invalid Meal join code: $cleanCode") }

        val targetInfo = messPhaseService.getPhaseInfo(meal.id)
        if (targetInfo.phase == MessPhase.PASSIVE) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot join a mess that is in PASSIVE phase.")
        }

        // Domain Rule: At most 1 SETUP-or-ACTIVE mess at a time (last-day exception allowed)
        messPhaseService.resolveJoinEligibility(user.id, targetInfo.startDate, membershipRepository)

        // Check if student already has a pending join request for this meal
        if (joinRequestRepository.existsByMessIdAndUserIdAndStatus(meal.id, user.id, JoinRequestStatus.PENDING)) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "You already have a pending join request for ${meal.name}. Please wait for owner approval."
            )
        }

        if (!request.roomNumber.isNullOrBlank()) {
            user.roomNumber = request.roomNumber.trim()
            userRepository.save(user)
        }

        // Create new pending join request
        val joinRequest = MealJoinRequest(
            messId = meal.id,
            userId = user.id,
            status = JoinRequestStatus.PENDING,
            requestNotes = request.notes?.trim()
        )
        joinRequest.user = user
        joinRequest.mess = meal
        val saved = joinRequestRepository.save(joinRequest)

        try {
            val managerMemberships = membershipRepository.findAllByMessIdAndStatus(meal.id, MembershipStatus.ACTIVE)
                .filter { it.role.isOwnerOrManager }
            val managerUserIds = managerMemberships.map { it.userId }

            if (managerUserIds.isNotEmpty()) {
                notificationService.sendPushToUsers(
                    userIds = managerUserIds,
                    title = "New Join Request",
                    body = "${user.fullName} requested to join ${meal.name}.",
                    data = mapOf(
                        "screen" to "join_requests",
                        "type" to "NEW_JOIN_REQUEST",
                        "messId" to meal.id,
                        "requestId" to saved.id
                    )
                )
            }
        } catch (e: Exception) {
            // Guard: notifications must never fail the join request creation
        }

        return mapJoinRequestDto(saved)
    }

    @Transactional(readOnly = true)
    fun getMyPendingJoinRequest(userEmail: String): MealJoinRequestDto? {
        val user = userRepository.findByEmail(userEmail)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "User not found") }

        return joinRequestRepository.findFirstByUserIdAndStatus(user.id, JoinRequestStatus.PENDING)
            .map { mapJoinRequestDto(it) }
            .orElse(null)
    }

    @Transactional
    fun cancelMyJoinRequest(userEmail: String, requestId: String): Map<String, String> {
        val user = userRepository.findByEmail(userEmail)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "User not found") }

        val request = joinRequestRepository.findById(requestId)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Join request not found") }

        if (request.userId != user.id) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "You cannot cancel another student's request")
        }

        if (request.status != JoinRequestStatus.PENDING) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Only pending requests can be cancelled")
        }

        joinRequestRepository.delete(request)
        return mapOf("message" to "Join request cancelled successfully")
    }

    @Transactional(readOnly = true)
    fun listJoinRequests(mealId: String, callerEmail: String): List<MealJoinRequestDto> {
        messAuthService.requireActiveManagerInMess(mealId, callerEmail, "review join requests")

        val requests = joinRequestRepository.findAllByMessIdOrderByCreatedAtDesc(mealId)
        val meal = messRepository.findById(mealId).orElse(null)
        val userIds = requests.flatMap { listOfNotNull(it.userId, it.reviewedById) }.toSet()
        val usersById = if (userIds.isEmpty()) emptyMap() else userRepository.findAllById(userIds).associateBy { it.id }

        return requests.map { mapJoinRequestDto(it, meal, usersById) }
    }

    private fun requireActiveManagerInMess(messId: String, callerEmail: String, actionDescription: String): Pair<User, MessMembership> {
        return messAuthService.requireActiveManagerInMess(messId, callerEmail, actionDescription)
    }

    @Transactional
    fun reviewJoinRequest(mealId: String, requestId: String, review: ReviewJoinRequest, callerEmail: String): MealJoinRequestDto {
        val (caller, _) = requireActiveManagerInMess(mealId, callerEmail, "review join requests")

        val joinReq = joinRequestRepository.findById(requestId)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Join request not found with ID: $requestId") }

        if (joinReq.messId != mealId) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Join request does not belong to this Meal")
        }

        if (joinReq.status != JoinRequestStatus.PENDING) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Join request has already been processed with status: ${joinReq.status}")
        }

        joinReq.reviewedById = caller.id
        joinReq.reviewedAt = LocalDateTime.now()

        if (review.approved) {
            val targetInfo = messPhaseService.getPhaseInfo(mealId)
            if (targetInfo.phase == MessPhase.PASSIVE) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot approve join requests when mess is in PASSIVE phase.")
            }

            // Domain Rule: At most 1 SETUP-or-ACTIVE mess at a time (last-day exception allowed)
            val eligibleStart = messPhaseService.resolveJoinEligibility(joinReq.userId, targetInfo.startDate, membershipRepository)
            val today = messPhaseService.todayDhaka()
            val effectiveJoinDate = when (targetInfo.phase) {
                MessPhase.SETUP -> if (eligibleStart.isAfter(targetInfo.startDate)) eligibleStart else targetInfo.startDate
                MessPhase.ACTIVE -> if (eligibleStart.isAfter(today)) eligibleStart else today
                MessPhase.PASSIVE -> today
            }

            joinReq.status = JoinRequestStatus.APPROVED

            val assignedRole = when (review.role) {
                null, UserRole.MEMBER, UserRole.STUDENT -> UserRole.MEMBER
                UserRole.CHEF -> UserRole.CHEF
                else -> throw ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Join approval can only assign MEMBER or CHEF role."
                )
            }

            // Always create a new membership period when rejoining so previous period's joinDate/leaveDate history is preserved
            val newMembership = MessMembership(
                messId = mealId,
                userId = joinReq.userId,
                role = assignedRole,
                status = MembershipStatus.ACTIVE,
                joinDate = effectiveJoinDate.atStartOfDay()
            )
            membershipRepository.save(newMembership)
        } else {
            joinReq.status = JoinRequestStatus.REJECTED
            if (!review.notes.isNullOrBlank()) {
                joinReq.requestNotes = listOfNotNull(joinReq.requestNotes, "Rejection: ${review.notes}").joinToString(" | ")
            }
        }

        val updated = joinRequestRepository.save(joinReq)

        try {
            val isApproved = updated.status == JoinRequestStatus.APPROVED
            val title = if (isApproved) "Join Request Approved" else "Join Request Declined"
            val body = if (isApproved)
                "Your request to join has been approved! Welcome to the mess."
            else
                "Your request to join was declined. ${review.notes ?: ""}".trim()
            val eventType = if (isApproved) "JOIN_REQUEST_APPROVED" else "JOIN_REQUEST_REJECTED"

            notificationService.sendPushToUser(
                userId = updated.userId,
                title = title,
                body = body,
                data = mapOf(
                    "screen" to (if (isApproved) "student_home" else "join_mess"),
                    "type" to eventType,
                    "messId" to mealId,
                    "requestId" to updated.id
                )
            )
        } catch (e: Exception) {
            // Guard: notifications must never fail the review
        }

        return mapJoinRequestDto(updated)
    }

    @Transactional(readOnly = true)
    fun getMealDetails(mealId: String, callerEmail: String? = null): MealDto {
        if (callerEmail != null) {
            messAuthService.requireActiveMemberInMess(mealId, callerEmail)
        }

        val meal = messRepository.findById(mealId)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Meal not found") }

        val activeMembers = membershipRepository.findAllByMessId(mealId)
            .filter { it.status == MembershipStatus.ACTIVE }

        val latestCycle = diningCycleRepository.findAllByMessIdOrderByCycleNumberDesc(mealId).firstOrNull()
        val phaseInfo = try {
            messPhaseService.getPhaseInfo(mealId)
        } catch (_: Exception) {
            null
        }

        return MealDto(
            id = meal.id,
            name = meal.name,
            code = meal.code,
            address = meal.address,
            createdById = meal.createdById,
            memberCount = activeMembers.size,
            currentCycleNumber = latestCycle?.cycleNumber ?: 1,
            currentCycleStatus = latestCycle?.status?.name ?: "ACTIVE",
            messPhase = phaseInfo?.phase ?: MessPhase.ACTIVE,
            startDate = phaseInfo?.startDate ?: latestCycle?.startDate,
            endDate = phaseInfo?.endDate ?: latestCycle?.scheduledEndDate,
            passiveStartDate = phaseInfo?.passiveStartDate ?: latestCycle?.scheduledEndDate?.plusDays(1),
            previousMessId = meal.previousMessId
        )
    }

    @Transactional(readOnly = true)
    fun getMembers(messId: String, callerEmail: String? = null): List<Map<String, Any?>> {
        val callerAuth = callerEmail?.let { messAuthService.requireActiveMemberInMess(messId, it) }
        val callerUserId = callerAuth?.first?.id
        val canViewContactPii = callerAuth?.second?.role?.isOwnerOrManager ?: true

        val memberships = membershipRepository.findAllByMessId(messId)
        val usersById = userRepository.findAllById(memberships.map { it.userId }.distinct()).associateBy { it.id }
        return memberships.map { m ->
            val u = m.user ?: usersById[m.userId]
            val includeContact = canViewContactPii || m.userId == callerUserId
            mapOf(
                "id" to m.id,
                "userId" to m.userId,
                "fullName" to u?.fullName,
                "email" to if (includeContact) u?.email else null,
                "phone" to if (includeContact) u?.phone else null,
                "studentId" to u?.studentId,
                "department" to u?.department,
                "university" to u?.university,
                "roomNumber" to u?.roomNumber,
                "role" to m.role.name,
                "canonicalRole" to m.role.canonicalRole.name,
                "status" to m.status.name,
                "joinDate" to m.joinDate
            )
        }
    }

    @Transactional(readOnly = true)
    fun getDiningConfig(messId: String, callerEmail: String? = null): DiningConfigDto {
        if (callerEmail != null) {
            messAuthService.requireActiveMemberInMess(messId, callerEmail)
        }

        val config = diningConfigRepository.findByMessId(messId)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Dining configuration not found") }

        val sessions = sessionConfigRepository.findAllByDiningConfigId(config.id)
            .map {
                val defaultStart = when (it.session) {
                    MealSession.BREAKFAST -> "07:30"
                    MealSession.LUNCH -> "13:00"
                    MealSession.DINNER -> "20:30"
                }
                val defaultEnd = when (it.session) {
                    MealSession.BREAKFAST -> "09:30"
                    MealSession.LUNCH -> "14:30"
                    MealSession.DINNER -> "22:00"
                }
                SessionConfigDto(
                    session = it.session,
                    unitValue = it.unitValue,
                    cutoffTime = it.cutoffTime,
                    isEnabled = it.isEnabled,
                    servingStartTime = it.servingStartTime ?: defaultStart,
                    servingEndTime = it.servingEndTime ?: defaultEnd
                )
            }

        return DiningConfigDto(
            defaultBreakfastOn = config.defaultBreakfastOn,
            defaultLunchOn = config.defaultLunchOn,
            defaultDinnerOn = config.defaultDinnerOn,
            currency = config.currency,
            sessions = sessions
        )
    }

    @Transactional
    fun updateDiningConfig(messId: String, sessionUpdates: List<SessionConfigDto>?, callerEmail: String? = null, newCarryForward: Boolean? = null): DiningConfigDto {
        if (callerEmail != null) {
            val caller = userRepository.findByEmail(callerEmail)
                .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "User not found") }
            val membership = membershipRepository.findByMessIdAndUserId(messId, caller.id)
                .orElseThrow { ResponseStatusException(HttpStatus.FORBIDDEN, "You do not belong to this Mess") }
            if (!membership.role.isOwnerOrManager) {
                throw ResponseStatusException(HttpStatus.FORBIDDEN, "Only Mess Owner or Managers can update dining config")
            }
        }

        val config = diningConfigRepository.findByMessId(messId)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Dining configuration not found") }

        val phase = messPhaseService.getPhase(messId)
        if (phase == MessPhase.PASSIVE) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot update configuration when mess is in PASSIVE phase.")
        }

        if (newCarryForward != null && newCarryForward != config.defaultCarryForward) {
            if (phase == MessPhase.ACTIVE) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Configuration rules are locked once the mess is ACTIVE.")
            }
            config.defaultCarryForward = newCarryForward
        }

        if (!sessionUpdates.isNullOrEmpty()) {
            for (su in sessionUpdates) {
                val existing = sessionConfigRepository.findByDiningConfigIdAndSession(config.id, su.session)
                if (existing.isPresent) {
                    val s = existing.get()
                    if (phase == MessPhase.ACTIVE) {
                        if (su.unitValue.compareTo(s.unitValue) != 0 || su.isEnabled != s.isEnabled) {
                            throw ResponseStatusException(
                                HttpStatus.BAD_REQUEST,
                                "Meal weights and enabled sessions are locked once the mess is ACTIVE. Only cutoff times can be updated."
                            )
                        }
                    } else {
                        when (su.session) {
                            MealSession.BREAKFAST -> config.defaultBreakfastOn = su.isEnabled
                            MealSession.LUNCH -> config.defaultLunchOn = su.isEnabled
                            MealSession.DINNER -> config.defaultDinnerOn = su.isEnabled
                        }
                        s.unitValue = su.unitValue
                        s.isEnabled = su.isEnabled
                    }
                    s.cutoffTime = su.cutoffTime
                    if (!su.servingStartTime.isNullOrBlank()) s.servingStartTime = su.servingStartTime.trim()
                    if (!su.servingEndTime.isNullOrBlank()) s.servingEndTime = su.servingEndTime.trim()
                    sessionConfigRepository.save(s)
                }
            }
        }
        diningConfigRepository.save(config)

        return getDiningConfig(messId)
    }

    @Transactional
    fun updateMemberRole(messId: String, membershipId: String, newRole: UserRole, callerEmail: String): Map<String, Any?> {
        requireActiveManagerInMess(messId, callerEmail, "update member roles")

        val membership = membershipRepository.findById(membershipId)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Member record not found") }

        if (membership.messId != messId) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Membership does not belong to this Meal")
        }

        if (membership.role.isOwnerOrManager) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot modify Owner or Manager role.")
        }

        if (newRole.isOwnerOrManager) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Role changes only support MEMBER <-> CHEF. Second manager can only be nominated during SETUP."
            )
        }

        val phase = messPhaseService.getPhase(messId)
        if (newRole == UserRole.CHEF && phase != MessPhase.SETUP) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Chef role can only be assigned during SETUP or when approving a new join request."
            )
        }

        membership.role = newRole
        val saved = membershipRepository.save(membership)

        return mapOf(
            "id" to saved.id,
            "userId" to saved.userId,
            "fullName" to saved.user?.fullName,
            "email" to saved.user?.email,
            "phone" to saved.user?.phone,
            "studentId" to saved.user?.studentId,
            "department" to saved.user?.department,
            "roomNumber" to saved.user?.roomNumber,
            "role" to saved.role.name,
            "status" to saved.status.name,
            "joinDate" to saved.joinDate
        )
    }

    @Transactional
    fun updateMemberRoom(messId: String, membershipId: String, newRoomNumber: String?, callerEmail: String): Map<String, Any?> {
        requireActiveManagerInMess(messId, callerEmail, "update member room numbers")

        val membership = membershipRepository.findById(membershipId)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Member record not found") }

        if (membership.messId != messId) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Membership does not belong to this Meal")
        }

        val user = membership.user
            ?: userRepository.findById(membership.userId).orElseThrow {
                ResponseStatusException(HttpStatus.NOT_FOUND, "User record not found")
            }

        user.roomNumber = newRoomNumber?.trim()?.ifBlank { null }
        val savedUser = userRepository.save(user)

        return mapOf(
            "id" to membership.id,
            "userId" to savedUser.id,
            "fullName" to savedUser.fullName,
            "email" to savedUser.email,
            "phone" to savedUser.phone,
            "studentId" to savedUser.studentId,
            "department" to savedUser.department,
            "roomNumber" to savedUser.roomNumber,
            "role" to membership.role.name,
            "status" to membership.status.name,
            "joinDate" to membership.joinDate
        )
    }

    @Transactional
    fun removeMember(messId: String, membershipId: String, callerEmail: String, reason: String? = null): Map<String, Any?> {
        val (caller, _) = requireActiveManagerInMess(messId, callerEmail, "remove members")

        val phase = messPhaseService.getPhase(messId)
        if (phase != MessPhase.ACTIVE) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Members can only be removed while the mess is ACTIVE.")
        }

        val membership = membershipRepository.findById(membershipId)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Member record not found") }

        if (membership.messId != messId) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Membership does not belong to this Meal")
        }

        if (membership.role.isOwnerOrManager) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot remove Meal Owner or Manager.")
        }

        val today = messPhaseService.todayDhaka()
        val effectiveFrom = today.plusDays(1)
        // Today's meals remain intact; leaveDate is inclusive (last dining day = today)
        membership.leaveDate = today.atTime(23, 59, 59)
        val cleanReason = reason?.trim()?.takeIf { it.isNotEmpty() } ?: "Removed by manager"
        membership.notes = "Removed by ${caller.fullName} effective $effectiveFrom: $cleanReason"
        val saved = membershipRepository.save(membership)

        return mapOf(
            "id" to saved.id,
            "userId" to saved.userId,
            "fullName" to saved.user?.fullName,
            "email" to saved.user?.email,
            "status" to saved.status.name,
            "leaveDate" to saved.leaveDate,
            "effectiveFrom" to effectiveFrom,
            "notes" to saved.notes
        )
    }

    @Transactional
    fun leaveMess(messId: String, callerEmail: String, reason: String? = null): Map<String, Any?> {
        val (caller, membership) = messAuthService.requireActiveMemberInMess(messId, callerEmail)

        val phase = messPhaseService.getPhase(messId)
        if (phase != MessPhase.ACTIVE) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Members can only leave while the mess is ACTIVE.")
        }

        if (membership.role.isOwnerOrManager) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Owner and Managers cannot leave an ACTIVE mess.")
        }

        val today = messPhaseService.todayDhaka()
        val effectiveFrom = today.plusDays(1)
        membership.leaveDate = today.atTime(23, 59, 59)
        val cleanReason = reason?.trim()?.takeIf { it.isNotEmpty() } ?: "Left voluntarily"
        membership.notes = "Left mess (${caller.fullName}) effective $effectiveFrom: $cleanReason"
        val saved = membershipRepository.save(membership)

        return mapOf(
            "id" to saved.id,
            "userId" to saved.userId,
            "fullName" to caller.fullName,
            "email" to caller.email,
            "status" to saved.status.name,
            "leaveDate" to saved.leaveDate,
            "effectiveFrom" to effectiveFrom,
            "notes" to saved.notes
        )
    }

    @Transactional
    fun nominateSecondManager(messId: String, membershipId: String, callerEmail: String): Map<String, Any?> {
        val (caller, callerMembership) = messAuthService.requireActiveMemberInMess(messId, callerEmail)
        if (!callerMembership.role.isOwner) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Only the Mess Owner can nominate a second manager.")
        }

        val phase = messPhaseService.getPhase(messId)
        if (phase != MessPhase.SETUP) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Second manager can only be nominated during SETUP phase.")
        }

        val existingSecondManager = membershipRepository.findAllByMessIdAndStatus(messId, MembershipStatus.ACTIVE)
            .any { it.role == UserRole.MANAGER }
        if (existingSecondManager) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "A second manager has already been nominated for this mess.")
        }

        val target = membershipRepository.findById(membershipId)
            .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Member record not found") }
        if (target.messId != messId || target.status != MembershipStatus.ACTIVE) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Target must be an active member of this mess.")
        }
        if (target.role == UserRole.CHEF || target.role.isOwnerOrManager) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Only a regular member can be nominated as second manager.")
        }

        val today = messPhaseService.todayDhaka()
        target.role = UserRole.MANAGER
        target.notes = "Nominated as 2nd Manager by ${caller.fullName} on $today"
        val saved = membershipRepository.save(target)

        return mapOf(
            "id" to saved.id,
            "userId" to saved.userId,
            "fullName" to saved.user?.fullName,
            "role" to saved.role.name,
            "notes" to saved.notes
        )
    }

    @Transactional
    fun updateStartDate(messId: String, newStartDate: LocalDate, callerEmail: String): Map<String, Any?> {
        val (_, callerMembership) = messAuthService.requireActiveMemberInMess(messId, callerEmail)
        if (!callerMembership.role.isOwner) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Only the Mess Owner can change the start date.")
        }

        val info = messPhaseService.getPhaseInfo(messId)
        if (info.phase != MessPhase.SETUP) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Start date can only be changed during SETUP phase.")
        }

        val today = messPhaseService.todayDhaka()
        if (newStartDate.isBefore(today)) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Start date cannot be in the past.")
        }

        val cycle = info.cycle
        cycle.startDate = newStartDate
        cycle.scheduledEndDate = com.example.messmate_backend.engine.CycleTimeline(
            startDate = newStartDate,
            targetActiveDays = cycle.targetActiveDays
        ).calculateScheduledEndDate()
        diningCycleRepository.save(cycle)

        // Sync SETUP members' joinDate to the new startDate
        val members = membershipRepository.findAllByMessIdAndStatus(messId, MembershipStatus.ACTIVE)
        val toUpdate = members.filter { m ->
            m.joinDate.toLocalDate() <= newStartDate || m.joinDate.toLocalDate() == info.startDate
        }.onEach { m ->
            m.joinDate = newStartDate.atStartOfDay()
        }
        if (toUpdate.isNotEmpty()) {
            membershipRepository.saveAll(toUpdate)
        }

        return mapOf(
            "messId" to messId,
            "startDate" to cycle.startDate,
            "endDate" to cycle.scheduledEndDate,
            "phase" to MessPhaseService.computeMessPhase(today, cycle.startDate, cycle.scheduledEndDate).name
        )
    }

    @Transactional
    fun cancelSetupMess(messId: String, callerEmail: String): Map<String, Any?> {
        val (caller, callerMembership) = messAuthService.requireActiveMemberInMess(messId, callerEmail)
        if (!callerMembership.role.isOwner) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Only the Mess Owner can cancel a mess.")
        }

        val phase = messPhaseService.getPhase(messId)
        if (phase != MessPhase.SETUP) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Mess can only be cancelled during SETUP phase.")
        }

        val approvedDeposits = depositRepository.findAllByMessIdAndStatusOrderByDepositDateDesc(messId, DepositStatus.APPROVED)
        if (approvedDeposits.isNotEmpty()) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot cancel a mess that already has approved deposits.")
        }

        val today = messPhaseService.todayDhaka()
        val members = membershipRepository.findAllByMessIdAndStatus(messId, MembershipStatus.ACTIVE)
        members.forEach { m ->
            m.status = MembershipStatus.LEFT
            m.leaveDate = today.atTime(23, 59, 59)
            m.notes = "Mess cancelled in SETUP by ${caller.fullName}"
        }
        if (members.isNotEmpty()) {
            membershipRepository.saveAll(members)
        }

        return mapOf("messId" to messId, "cancelled" to true)
    }

    private fun mapJoinRequestDto(
        req: MealJoinRequest,
        cachedMeal: Mess? = null,
        usersById: Map<String, User>? = null
    ): MealJoinRequestDto {
        val u = usersById?.get(req.userId) ?: req.user
        val reviewer = req.reviewedById?.let { usersById?.get(it) ?: req.reviewedBy }
        val meal = cachedMeal ?: req.mess
        return MealJoinRequestDto(
            id = req.id,
            mealId = req.messId,
            mealName = meal?.name ?: "Meal Group",
            userId = req.userId,
            userName = u?.fullName ?: "Student",
            userEmail = u?.email ?: "",
            userPhone = u?.phone,
            studentId = u?.studentId,
            department = u?.department,
            roomNumber = u?.roomNumber,
            status = req.status,
            requestNotes = req.requestNotes,
            reviewedByName = reviewer?.fullName,
            reviewedAt = req.reviewedAt,
            createdAt = req.createdAt
        )
    }
}
