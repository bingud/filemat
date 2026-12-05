package org.filemat.server.module.log.service

import com.github.f4b6a3.ulid.UlidCreator
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.filemat.server.common.State
import org.filemat.server.common.util.dto.RequestMeta
import org.filemat.server.module.admin.model.LogMeta
import org.filemat.server.module.log.repository.LogRepository
import org.filemat.server.module.log.model.LogLevel
import org.filemat.server.module.log.model.LogType
import org.filemat.server.module.user.model.UserAction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

class LogServiceTest {

    private val logRepository = mockk<LogRepository>(relaxed = true)
    private val service = LogService(logRepository, State(env = emptyMap()))

    @Test
    fun `a failed log query is logged with the requesting user as initiator`() {
        val adminId = UlidCreator.getUlid()
        val targetId = UlidCreator.getUlid()
        every { logRepository.getPage(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws RuntimeException("db down")

        val result = service.getLogs(
            RequestMeta(initiatorId = adminId, targetId = targetId, ip = "127.0.0.1", action = UserAction.GET_LOGS),
            LogMeta(page = 0, amount = 50, searchText = null, userId = null, targetId = null, ip = null, severityList = emptyList(), logTypeList = emptyList(), fromDate = null, toDate = null),
        )

        assertTrue(result.hasError)
        verify(timeout = 5_000) {
            logRepository.insertLog(
                level = any(), type = any(), action = any(), createdDate = any(), description = "Failed to get logs from database.",
                message = any(), initiatorId = adminId.toString(), initiatorIp = "127.0.0.1", targetId = any(), meta = any(),
            )
        }
    }

    @Test
    fun `logged metadata values are cut to 256 characters`() {
        val captured = mutableListOf<String?>()
        every { logRepository.insertLog(any(), any(), any(), any(), any(), any(), any(), any(), any(), captureNullable(captured)) } returns 1

        service.createLog(
            level = LogLevel.WARN, type = LogType.AUTH, action = UserAction.LOGIN, createdDate = 0,
            description = "Failed login - Invalid username", message = "",
            meta = mapOf("target-username" to "x".repeat(2_000_000), "ip" to "127.0.0.1"),
        )

        val stored = captured.single()!!
        assertTrue(stored.contains("\"target-username\":\"${"x".repeat(256)}\""), stored.take(300))
        assertTrue(stored.length < 400)
        assertTrue(stored.contains("127.0.0.1"))
    }

    @AfterEach
    fun clearRequest() = RequestContextHolder.resetRequestAttributes()

    private fun inRequestFrom(address: String) {
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(MockHttpServletRequest().apply { remoteAddr = address }))
    }

    private fun verifyStoredIp(ip: String?, action: UserAction) = verify(timeout = 5_000) {
        logRepository.insertLog(
            level = any(), type = any(), action = action.index, createdDate = any(), description = any(),
            message = any(), initiatorId = any(), initiatorIp = ip, targetId = any(), meta = any(),
        )
    }

    @Test
    fun `an audit row made during a request records the client address when none is passed`() {
        inRequestFrom("192.168.1.20")

        service.info(type = LogType.AUDIT, action = UserAction.DELETE_FILE_SHARE, description = "Public file share deleted", initiatorId = UlidCreator.getUlid())

        verifyStoredIp("192.168.1.20", UserAction.DELETE_FILE_SHARE)
    }

    @Test
    fun `an address the caller passes wins over the request's`() {
        inRequestFrom("192.168.1.20")

        service.info(type = LogType.AUDIT, action = UserAction.SET_TOTP_MFA_REQUIRED, description = "x", initiatorIp = "10.0.0.5")

        verifyStoredIp("10.0.0.5", UserAction.SET_TOTP_MFA_REQUIRED)
    }

    @Test
    fun `a row made outside a request has no address`() {
        service.info(type = LogType.AUDIT, action = UserAction.APP_SETUP, description = "x")

        verifyStoredIp(null, UserAction.APP_SETUP)
    }
}
