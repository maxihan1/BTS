// PAT Bearer 토큰을 Spring SecurityContext에 설정하는 필터 — JWT 필터 이전에 실행 (Task 24)

package com.atlas.bts.identity.web

import com.atlas.bts.identity.pat.AuthPlatformUnavailableException
import com.atlas.bts.identity.pat.PatUserResolver
import com.atlas.bts.identity.pat.PersonalAccessToken
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.filter.OncePerRequestFilter

/**
 * PAT Bearer 토큰 인증 필터 (FR-AU-09 Task 24).
 *
 * `Authorization: Bearer pat_xxx` 형식의 요청을 감지하여 [PatUserResolver.resolvePatUserId] 로 PAT 주인
 * (BTS PAT 먼저, 없으면 Auth_platform PAT — FR-API-04)을 찾고, 찾으면 [SecurityContextHolder] 에 인증 정보를 설정한다.
 *
 * Spring Security JWT 필터보다 먼저 실행되어야 한다. SecurityConfig 에서
 * `addFilterBefore(patAuthenticationFilter, BearerTokenAuthenticationFilter::class.java)` 로 등록.
 *
 * ## 보안 정책
 * - EC-26: token 이 "pat_" prefix 로 시작하는 경우에만 이 필터가 처리한다.
 * - PAT 검증 실패(만료·revoke·미존재) 시 SecurityContext 를 설정하지 않고 필터 체인을 계속 진행한다.
 *   이후 JWT 필터 또는 인가 체크에서 401 이 반환된다.
 * - Auth_platform 에 물어보지 못해 맞는지 모르면 여기서 503 으로 끝낸다 — 클라이언트가 거절과 구분해 다시 보낸다.
 *   로그인이 필요 없는 경로도 PAT 를 붙여 부르면 같다.
 * - 검증 실패 원인은 외부에 노출하지 않는다 (내부 로깅 한정).
 */
class PatAuthenticationFilter(
    private val patUserResolver: PatUserResolver,
) : OncePerRequestFilter() {

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val rawToken = extractPatToken(request)

        if (rawToken != null) {
            val userId =
                try {
                    patUserResolver.resolvePatUserId(rawToken)
                } catch (_: AuthPlatformUnavailableException) {
                    writeUnavailable(response)
                    return
                }
            if (userId != null) {
                val auth =
                    UsernamePasswordAuthenticationToken(
                        userId.toString(),
                        null,
                        listOf(SimpleGrantedAuthority("ROLE_PAT")),
                    )
                SecurityContextHolder.getContext().authentication = auth
            }
        }

        filterChain.doFilter(request, response)
    }

    /**
     * 503 본문을 직접 쓴다. `sendError(503)` 은 `/error` 로 ERROR 디스패치되는데, 이 필터는 거기서 돌지 않고 `/error` 는
     * 로그인이 있어야 해서 응답이 401 로 바뀐다(SecurityConfig `/error` 주석).
     */
    private fun writeUnavailable(response: HttpServletResponse) {
        response.status = HttpStatus.SERVICE_UNAVAILABLE.value()
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = Charsets.UTF_8.name()
        response.writer.write(UNAVAILABLE_BODY)
    }

    /**
     * `Authorization: Bearer pat_xxx` 헤더에서 PAT raw token 을 추출한다.
     *
     * EC-26: "pat_" prefix 가 있는 경우에만 반환. 그 외 (JWT 등) 는 null.
     */
    private fun extractPatToken(request: HttpServletRequest): String? {
        val header = request.getHeader("Authorization") ?: return null
        if (!header.startsWith("Bearer ")) return null
        val token = header.removePrefix("Bearer ")
        return if (token.startsWith(PersonalAccessToken.TOKEN_PREFIX)) token else null
    }

    private companion object {
        /** 로그인 · 계정 연결이 외부 인증 서버에 닿지 못할 때와 같은 코드 */
        const val UNAVAILABLE_BODY = """{"error":"provider_unavailable"}"""
    }
}
