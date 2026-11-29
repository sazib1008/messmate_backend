package com.example.messmate_backend.service

import com.example.messmate_backend.entity.MessMembership
import com.example.messmate_backend.entity.User
import com.example.messmate_backend.model.enums.MembershipStatus
import com.example.messmate_backend.model.enums.UserRole
import com.example.messmate_backend.repository.MessMembershipRepository
import com.example.messmate_backend.repository.UserRepository
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

@Service
class MessAuthorizationService(
    private val userRepository: UserRepository,
    private val membershipRepository: MessMembershipRepository
) {
    fun resolveCaller(callerIdentifier: String): User {
        return userRepository.findByEmail(callerIdentifier)
            .orElseGet {
                userRepository.findById(callerIdentifier)
                    .orElseThrow { ResponseStatusException(HttpStatus.NOT_FOUND, "Caller not found") }
            }
    }

    /**
     * Requires the caller to hold an ACTIVE membership in [messId] (any role).
     * Throws 403 FORBIDDEN if the caller is not a member of [messId] or membership is not ACTIVE.
     */
    fun requireActiveMemberInMess(messId: String, callerIdentifier: String): Pair<User, MessMembership> {
        val caller = resolveCaller(callerIdentifier)
        val membership = membershipRepository.findByMessIdAndUserId(messId, caller.id)
            .orElseThrow { ResponseStatusException(HttpStatus.FORBIDDEN, "You do not belong to this Mess") }
        if (membership.status != MembershipStatus.ACTIVE) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Your membership in this Mess is not active")
        }
        return Pair(caller, membership)
    }

    /**
     * Requires the caller to hold an ACTIVE membership in [messId] with OWNER/PRIMARY_MANAGER/MANAGER role.
     */
    fun requireActiveManagerInMess(
        messId: String,
        callerIdentifier: String,
        actionDescription: String
    ): Pair<User, MessMembership> {
        val (caller, membership) = requireActiveMemberInMess(messId, callerIdentifier)
        if (!membership.role.isOwnerOrManager) {
            throw ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Only active Mess Owner or Managers can $actionDescription"
            )
        }
        return Pair(caller, membership)
    }

    /**
     * Requires the caller to hold an ACTIVE membership in [messId] with per-mess role CHEF, OWNER,
     * PRIMARY_MANAGER, or MANAGER (checked against the mess's membership record, not the JWT role).
     */
    fun requireActiveChefOrManagerInMess(messId: String, callerIdentifier: String): Pair<User, MessMembership> {
        val (caller, membership) = requireActiveMemberInMess(messId, callerIdentifier)
        if (membership.role != UserRole.CHEF && !membership.role.isOwnerOrManager) {
            throw ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Only active Chef, Owner, or Managers of this Mess can view kitchen headcount"
            )
        }
        return Pair(caller, membership)
    }
}
