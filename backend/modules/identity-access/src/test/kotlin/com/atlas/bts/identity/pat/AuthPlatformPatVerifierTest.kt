// AuthPlatformPatVerifier 단위 테스트 — loopback stub Auth whoami 로 연결 · 거절 · 캐시 · 장애 · kill switch 경로 확인 (FR-API-04)

package com.atlas.bts.identity.pat

import com.atlas.bts.identity.provider.ldap.ExternalAccount
import com.atlas.bts.identity.provider.ldap.ExternalAccountRepository
import com.atlas.bts.identity.provider.oidc.AuthPlatformRegistrationRunner.Companion.OIDC_PROVIDER_ID
import com.atlas.bts.identity.provider.oidc.OidcProviderConfig
import com.atlas.bts.identity.provider.oidc.OidcProviderConfigReader
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * JDK [HttpServer] 를 Auth_platform whoami stub 으로 띄워 실제 RestClient 로 확인한다 — 신규 의존성 0.
 * 테스트마다 확인기를 새로 만들어 캐시가 섞이지 않는다.
 */
class AuthPlatformPatVerifierTest {
    private val hits = AtomicInteger()
    private val lastAuthorization = AtomicReference<String?>()
    private var stubStatus = 200
    private var stubBody = """{"userId":"$AUTH_SUB","username":"alice","authMethod":"pat"}"""

    /** 답하기 전에 할 일 — 동시 확인 상한을 볼 때만 붙잡아 둔다 */
    private var beforeAnswer: () -> Unit = {}
    private val serverThreads = Executors.newCachedThreadPool()

    private lateinit var server: HttpServer
    private val externalAccounts: ExternalAccountRepository = mockk()
    private val ssoConfigs: OidcProviderConfigReader = mockk()

    @BeforeEach
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = serverThreads
        server.createContext("/api/v1/users/me/whoami") { exchange ->
            hits.incrementAndGet()
            lastAuthorization.set(exchange.requestHeaders.getFirst("Authorization"))
            beforeAnswer()
            val bytes = stubBody.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(stubStatus, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        every { externalAccounts.findByProviderIdAndExternalSubject(any(), any()) } returns null
        every { externalAccounts.findByProviderIdAndExternalSubject(OIDC_PROVIDER_ID, AUTH_SUB) } returns linked()
        every { ssoConfigs.findEnabledByRegistrationId("auth") } returns mockk<OidcProviderConfig>()
    }

    @AfterEach
    fun stopServer() {
        server.stop(0)
        serverThreads.shutdownNow()
    }

    private fun verifier(issuer: String = stubIssuer()) = AuthPlatformPatVerifier(externalAccounts, ssoConfigs, issuer)

    private fun stubIssuer() = "http://127.0.0.1:${server.address.port}/"

    @Test
    fun `Auth 가 pat 로 확인하면 SSO 로 연결된 BTS 사용자 id 를 돌려준다`() {
        assertThat(verifier().resolveUserId(RAW)).isEqualTo(BTS_USER_ID)
        assertThat(lastAuthorization.get()).isEqualTo("Bearer $RAW")
    }

    @Test
    fun `SSO 연결 행이 없으면 null`() {
        stubBody = """{"userId":"${UUID.randomUUID()}","authMethod":"pat"}"""

        assertThat(verifier().resolveUserId(RAW)).isNull()
    }

    @Test
    fun `Auth 가 401 이면 null`() {
        stubStatus = 401
        stubBody = """{"error":"invalid_token"}"""

        assertThat(verifier().resolveUserId(RAW)).isNull()
    }

    @Test
    fun `authMethod 가 pat 이 아니면 null`() {
        stubBody = """{"userId":"$AUTH_SUB","authMethod":"session"}"""

        assertThat(verifier().resolveUserId(RAW)).isNull()
    }

    @Test
    fun `확인 성공은 캐시한다 — 두 번 불러도 HTTP 는 1번`() {
        val verifier = verifier()

        verifier.resolveUserId(RAW)
        assertThat(verifier.resolveUserId(RAW)).isEqualTo(BTS_USER_ID)
        assertThat(hits.get()).isEqualTo(1)
    }

    @Test
    fun `거절도 캐시한다 — 두 번 불러도 HTTP 는 1번`() {
        stubStatus = 401
        val verifier = verifier()

        verifier.resolveUserId(RAW)
        assertThat(verifier.resolveUserId(RAW)).isNull()
        assertThat(hits.get()).isEqualTo(1)
    }

    @Test
    fun `Auth 장애(5xx)는 거절이 아니라 예외이고 기억하지 않는다 — 돌아오면 바로 확인된다`() {
        stubStatus = 503
        val verifier = verifier()

        repeat(2) { expectUnavailable { verifier.resolveUserId(RAW) } }
        assertThat(hits.get()).isEqualTo(2)

        stubStatus = 200
        assertThat(verifier.resolveUserId(RAW)).isEqualTo(BTS_USER_ID)
    }

    @Test
    fun `401·403 이 아닌 4xx(배포 중 404 등)는 거절이 아니라 장애 — 예외이고 기억하지 않는다`() {
        stubStatus = 404
        val verifier = verifier()

        repeat(2) { expectUnavailable { verifier.resolveUserId(RAW) } }
        assertThat(hits.get()).isEqualTo(2)
    }

    @Test
    fun `Auth 에 연결하지 못하면 예외`() {
        val closedPort = ServerSocket(0).use { it.localPort }

        expectUnavailable { verifier(issuer = "http://127.0.0.1:$closedPort").resolveUserId(RAW) }
    }

    @Test
    fun `200 인데 본문이 비었거나 깨졌으면 예외`() {
        for (body in listOf("", "<html>")) {
            stubBody = body

            expectUnavailable { verifier().resolveUserId(RAW) }
        }
    }

    @Test
    fun `동시 확인이 상한에 차면 Auth 를 부르지 않고 바로 예외 — 자리가 나면 확인된다`() {
        val limit = 8
        val arrived = CountDownLatch(limit)
        val release = CountDownLatch(1)
        beforeAnswer = {
            arrived.countDown()
            release.await(5, SECONDS)
        }
        val verifier = verifier()
        val callers = Executors.newFixedThreadPool(limit)
        try {
            // RAW 와 겹치면 마지막 확인이 캐시로 통과해 자리를 돌려줬는지 보지 못한다
            val others = (0 until limit).map { RAW.dropLast(1) + ('a' + it) }
            val waiting = others.map { callers.submit<UUID?> { verifier.resolveUserId(it) } }
            assertThat(arrived.await(5, SECONDS)).isTrue()

            expectUnavailable { verifier.resolveUserId(RAW) }
            assertThat(hits.get()).isEqualTo(limit)

            release.countDown()
            waiting.forEach { assertThat(it.get(5, SECONDS)).isEqualTo(BTS_USER_ID) }
            assertThat(verifier.resolveUserId(RAW)).isEqualTo(BTS_USER_ID)
        } finally {
            release.countDown()
            callers.shutdownNow()
        }
    }

    @Test
    fun `SSO 를 끄면(kill switch) 캐시에 있던 토큰도 HTTP 없이 null`() {
        val verifier = verifier()
        verifier.resolveUserId(RAW)
        every { ssoConfigs.findEnabledByRegistrationId("auth") } returns null

        assertThat(verifier.resolveUserId(RAW)).isNull()
        assertThat(hits.get()).isEqualTo(1)
    }

    @Test
    fun `PAT 형식이 아니면 HTTP 없이 null`() {
        assertThat(verifier().resolveUserId("pat_short")).isNull()
        assertThat(hits.get()).isZero()
    }

    @Test
    fun `issuer 설정이 없으면 HTTP 없이 null`() {
        assertThat(verifier(issuer = "").resolveUserId(RAW)).isNull()
        assertThat(hits.get()).isZero()
    }

    /** 맞는지 모른다 — null(거절)로 뭉개지면 클라이언트가 401 을 받고 포기한다 */
    private fun expectUnavailable(call: () -> Unit) {
        assertThatThrownBy(call).isInstanceOf(AuthPlatformUnavailableException::class.java)
    }

    private fun linked() =
        ExternalAccount(
            id = UUID.randomUUID(),
            providerId = OIDC_PROVIDER_ID,
            externalSubject = AUTH_SUB,
            userId = BTS_USER_ID,
            groups = emptyList(),
            failedAttempts = 0,
            lockedUntil = null,
            lastLoginAt = null,
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH,
        )

    private companion object {
        val RAW = "pat_" + "A1b2".repeat(12)
        const val AUTH_SUB = "11111111-1111-4111-8111-111111111111"
        val BTS_USER_ID: UUID = UUID.fromString("22222222-2222-4222-8222-222222222222")
    }
}
