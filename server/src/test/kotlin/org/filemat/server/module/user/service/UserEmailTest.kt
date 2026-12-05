package org.filemat.server.module.user.service

import com.github.f4b6a3.ulid.UlidCreator
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.filemat.server.common.State
import org.filemat.server.common.util.dto.RequestMeta
import org.filemat.server.module.user.model.User
import org.filemat.server.module.user.model.UserAction
import org.filemat.server.module.user.repository.UserRepository
import org.filemat.server.testutil.assertError
import org.filemat.server.testutil.assertNotFound
import org.filemat.server.testutil.assertRejected
import org.filemat.server.testutil.assertSuccess
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Addresses are stored as typed with the domain lowercased, and a login still finds accounts stored the older ways
 */
class UserEmailTest {

    private val repository = mockk<UserRepository>(relaxed = true)
    private val service = UserService(repository, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), State(env = emptyMap()))

    /** The accounts in the database, by stored address */
    private val stored = mutableMapOf<String, User>()

    init {
        every { repository.getByEmail(any()) } answers { stored[firstArg()] }
    }

    private fun account(email: String) = User(
        userId = UlidCreator.getUlid(), email = email, username = "u${stored.size}", password = "x",
        mfaTotpSecret = null, mfaTotpStatus = false, mfaTotpCodes = null, mfaTotpRequired = false,
        createdDate = 0, lastLoginDate = null, isBanned = false, homeFolderPath = null,
    ).also { stored[email] = it }

    private fun login(typed: String) = service.getUserByLoginEmail(typed, UserAction.LOGIN)

    @Test
    fun `a login finds an address stored now whatever the domain's case`() {
        val user = account("John.Doe@example.com")

        assertEquals(user, login(" John.Doe@EXAMPLE.com ").value)
    }

    @Test
    fun `the part before the @ is compared as typed`() {
        account("John.Doe@example.com")

        assertNotFound(login("john.doe@example.com"))
    }

    @Test
    fun `an account stored before with capitals in its domain still logs in as typed`() {
        val user = account("bob@Example.COM")

        assertEquals(user, login("bob@Example.COM").value)
    }

    @Test
    fun `an account the old admin creation rewrote logs in with the address it was given`() {
        val gmail = account("johndoe@gmail.com")
        val tagged = account("ann@example.com")

        assertEquals(gmail, login("john.doe@gmail.com").value)
        assertEquals(tagged, login("ann+work@example.com").value)
    }

    @Test
    fun `an exact match wins over an old rewritten one`() {
        account("johndoe@gmail.com")
        val exact = account("john.doe@gmail.com")

        assertEquals(exact, login("john.doe@gmail.com").value)
    }

    @Test
    fun `a database failure is an error, not a missing account`() {
        every { repository.getByEmail(any()) } throws RuntimeException("db down")

        assertError(login("a@example.com"))
    }

    @Test
    fun `a changed address is stored as typed with the domain lowercased`() {
        val userId = UlidCreator.getUlid()
        val saved = slot<String>()
        every { repository.updateEmail(userId, capture(saved)) } returns 1

        assertSuccess(service.changeEmail(RequestMeta(targetId = userId, action = UserAction.UPDATE_EMAIL), "  Jane.Roe+x@Mail.EXAMPLE.org "))

        assertEquals("Jane.Roe+x@mail.example.org", saved.captured)
    }

    @Test
    fun `a change to an address that differs only in the domain's case is refused as already used`() {
        account("jane@example.org")

        assertRejected(service.changeEmail(RequestMeta(targetId = UlidCreator.getUlid(), action = UserAction.UPDATE_EMAIL), "jane@EXAMPLE.org"))

        verify(exactly = 0) { repository.updateEmail(any(), any()) }
    }
}
