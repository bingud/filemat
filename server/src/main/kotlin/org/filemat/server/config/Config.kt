package org.filemat.server.config

import me.desair.tus.server.TusFileUploadService
import org.filemat.server.common.State
import org.filemat.server.config.auth.BoundedPasswordEncoder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.DependsOn
import org.springframework.context.annotation.Lazy
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate


@Configuration
class Config {

    @Bean
    fun passwordEncoder(): PasswordEncoder {
        return BoundedPasswordEncoder(Argon2PasswordEncoder(16, 32, 2, 65536, 5), BoundedPasswordEncoder.defaultPermits())
    }

}

@Configuration
class TransactionTemplateConfig(
) {

    companion object {
        lateinit var instance: TransactionTemplate
    }

    @Bean
    fun transactionTemplate(transactionManager: PlatformTransactionManager): TransactionTemplate {
        instance = TransactionTemplate(transactionManager)
        return instance
    }

}