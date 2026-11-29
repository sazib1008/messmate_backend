package com.example.messmate_backend.security

import com.example.messmate_backend.model.enums.MembershipStatus
import com.example.messmate_backend.repository.MessMembershipRepository
import com.example.messmate_backend.repository.UserRepository
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.userdetails.User
import org.springframework.security.core.userdetails.UserDetails
import org.springframework.security.core.userdetails.UserDetailsService
import org.springframework.security.core.userdetails.UsernameNotFoundException
import org.springframework.stereotype.Service

@Service
class CustomUserDetailsService(
    private val userRepository: UserRepository,
    private val membershipRepository: MessMembershipRepository
) : UserDetailsService {

    override fun loadUserByUsername(email: String): UserDetails {
        val user = userRepository.findByEmail(email)
            .orElseThrow { UsernameNotFoundException("User not found with email: $email") }

        val activeMemberships = membershipRepository.findAllByUserId(user.id)
            .filter { it.status == MembershipStatus.ACTIVE }

        val authorities = if (activeMemberships.isEmpty()) {
            listOf(SimpleGrantedAuthority("ROLE_STUDENT"))
        } else {
            activeMemberships.map { SimpleGrantedAuthority("ROLE_${it.role.name}") }.distinct()
        }

        return User(
            user.email,
            user.passwordHash,
            authorities
        )
    }
}
