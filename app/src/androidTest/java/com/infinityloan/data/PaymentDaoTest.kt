package com.infinityloan.data

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class PaymentDaoTest {

    private lateinit var database: InfinityDatabase

    private suspend fun insertLoanWithDueInstallment(loan: LoanEntity) {
        database.loans().insert(loan)
        // The installment schedule stores original contractual principal;
        // any principal already repaid must be reflected in its paid ledger.
        // Using only balanceMinor as principal creates an impossible schedule
        // whenever the loan has already been amortized.
        require(loan.balanceMinor in 0L..loan.principalMinor)
        val alreadyPaidPrincipal = loan.principalMinor - loan.balanceMinor
        database.installments().insertAll(
            listOf(LoanInstallmentEntity(
                loanId = loan.id, number = 1,
                dueDate = LocalDate.now().minusDays(1).toString(),
                principalMinor = loan.principalMinor, interestMinor = 0L,
                totalMinor = loan.principalMinor,
                remainingPrincipalMinor = loan.balanceMinor,
                status = if (alreadyPaidPrincipal == 0L) "PENDING" else "PARTIAL",
                paidPrincipalMinor = alreadyPaidPrincipal
            ))
        )
    }

    @Before
    fun setup() {
        val context: Context =
            InstrumentationRegistry.getInstrumentation().targetContext

        database = Room.inMemoryDatabaseBuilder(
            context,
            InfinityDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun cleanup() {
        database.close()
    }

    @Test
    fun cashMovementFlowEmitsWhenMovementIsInsertedWithoutChangingSession() = runBlocking {
        val session = CashSessionEntity(
            sessionId = "CASH-FLOW-SESSION-001",
            staffId = "CASH-FLOW-STAFF-001",
            currency = "DOP",
            openingMinor = 5000L,
            openedAt = 1_800_000_000_000L
        )
        database.cashSessions().insertSession(session)

        val movementEmission = async(Dispatchers.Unconfined) {
            database.cashSessions().observeAllMovements().first { rows ->
                rows.any { it.operationId == "CASH-FLOW-MOVEMENT-001" }
            }
        }

        database.cashSessions().insertMovement(
            CashMovementEntity(
                operationId = "CASH-FLOW-MOVEMENT-001",
                sessionId = session.sessionId,
                type = "CASH_IN",
                amountMinor = 1250L,
                reason = "Prueba de actualización en vivo",
                createdAt = 1_800_000_000_100L
            )
        )

        val observed = movementEmission.await()
        assertEquals(1, observed.size)
        assertEquals(1250L, observed.single().amountMinor)
        assertEquals(session.sessionId, observed.single().sessionId)
    }

    @Test
    fun cashReconciliationProjectionRecalculatesAfterCashMovements() = runBlocking {
        val session = CashSessionEntity(
            sessionId = "CASH-RECON-SESSION-001",
            staffId = "CASH-RECON-STAFF-001",
            currency = "DOP",
            openingMinor = 5000L,
            openedAt = 1_800_000_100_000L
        )
        database.cashSessions().insertSession(session)

        val reconciled = async(Dispatchers.Unconfined) {
            database.cashSessions().observeCashReconciliation().first { rows ->
                rows.any { it.sessionId == session.sessionId && it.expectedCashMinor == 5750L }
            }
        }

        database.cashSessions().insertMovement(
            CashMovementEntity(
                operationId = "CASH-RECON-IN-001",
                sessionId = session.sessionId,
                type = "CASH_IN",
                amountMinor = 1250L,
                reason = "Ingreso de prueba",
                createdAt = 1_800_000_100_100L
            )
        )
        database.cashSessions().insertMovement(
            CashMovementEntity(
                operationId = "CASH-RECON-OUT-001",
                sessionId = session.sessionId,
                type = "CASH_OUT",
                amountMinor = 500L,
                reason = "Egreso de prueba",
                createdAt = 1_800_000_100_200L
            )
        )

        val row = reconciled.await().single { it.sessionId == session.sessionId }
        assertEquals("DOP", row.currency)
        assertEquals(5000L, row.openingMinor)
        assertEquals(5750L, row.expectedCashMinor)
        assertEquals(null, row.closedAt)
        assertEquals(null, row.countedClosingMinor)
    }

    @Test
    fun cashReconciliationProjectionReflectsPhysicalCloseAndVariance() = runBlocking {
        val session = CashSessionEntity(
            sessionId = "CASH-RECON-CLOSE-001",
            staffId = "CASH-RECON-CLOSE-STAFF",
            currency = "DOP",
            openingMinor = 10000L,
            openedAt = 1_800_000_200_000L
        )
        database.openCashSession(session)
        database.postCashMovement(
            CashMovementEntity(
                operationId = "CASH-RECON-CLOSE-IN-001",
                sessionId = session.sessionId,
                type = "CASH_IN",
                amountMinor = 2500L,
                reason = "Ingreso para prueba de cierre",
                createdAt = 1_800_000_200_100L
            )
        )

        database.closeCashSession(
            sessionId = session.sessionId,
            countedMinor = 12000L,
            closedAt = 1_800_000_200_200L
        )

        val row = database.cashSessions().observeCashReconciliation().first { rows ->
            rows.any { it.sessionId == session.sessionId && it.closedAt != null }
        }.single { it.sessionId == session.sessionId }

        assertEquals(12500L, row.expectedCashMinor)
        assertEquals(12000L, row.countedClosingMinor)
        assertEquals(1_800_000_200_200L, row.closedAt)
        assertEquals(-500L, Math.subtractExact(row.countedClosingMinor!!, row.expectedCashMinor))
    }

    @Test
    fun duplicatePaymentDoesNotReduceBalanceTwice() = runBlocking {

        val client = ClientEntity(
            fullName = "Cliente de prueba",
            documentNumber = "TEST-001",
            phone = "0000000000",
            address = "Prueba"
        )

        database.clients().insert(client)

        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 10000L,
            currency = "DOP",
            periodicRate = "0.05",
            periods = 12,
            method = "FRENCH"
        )

        insertLoanWithDueInstallment(loan)

        val payment = PaymentEntity(
            operationId = "PAYMENT-TEST-001",
            loanId = loan.id,
            amountMinor = 1000L,
            reference = "Prueba"
        )

        val firstResult =
            database.payments().postPayment(payment)

        val secondResult =
            database.payments().postPayment(payment)

        val updatedLoan =
            database.payments().findLoan(loan.id)

        assertEquals(PaymentPostResult.POSTED, firstResult)
        assertEquals(PaymentPostResult.DUPLICATE, secondResult)
        assertEquals(9000L, updatedLoan?.balanceMinor)
    }
        @Test
    fun invalidPaymentsDoNotChangeLoanBalance() = runBlocking {

        val client = ClientEntity(
            fullName = "Cliente de validación",
            documentNumber = "TEST-INVALID-001",
            phone = "0000000000",
            address = "Prueba"
        )

        database.clients().insert(client)

        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 10000L,
            currency = "DOP",
            periodicRate = "0.05",
            periods = 12,
            method = "FRENCH"
        )

        insertLoanWithDueInstallment(loan)

        val zeroPayment = PaymentEntity(
            operationId = "TEST-ZERO-001",
            loanId = loan.id,
            amountMinor = 0L,
            reference = "Prueba cero"
        )

        val negativePayment = PaymentEntity(
            operationId = "TEST-NEGATIVE-001",
            loanId = loan.id,
            amountMinor = -100L,
            reference = "Prueba negativa"
        )

        val excessivePayment = PaymentEntity(
            operationId = "TEST-EXCESSIVE-001",
            loanId = loan.id,
            amountMinor = 10001L,
            reference = "Prueba exceso"
        )

        assertEquals(
            PaymentPostResult.INVALID_AMOUNT,
            database.payments().postPayment(zeroPayment)
        )

        assertEquals(
            PaymentPostResult.INVALID_AMOUNT,
            database.payments().postPayment(negativePayment)
        )

        assertEquals(PaymentPostResult.POSTED, database.payments().postPayment(excessivePayment))
        val updatedLoan = database.payments().findLoan(loan.id)
        val excessCredit = database.customerCredits().getBalance(client.id, "DOP")
        assertEquals(0L, updatedLoan?.balanceMinor)
        assertEquals(1L, excessCredit)
    }

    @Test
    fun paymentsForMissingOrInactiveLoansAreRejected() = runBlocking {

        val client = ClientEntity(
            fullName = "Cliente de estado",
            documentNumber = "TEST-STATUS-001",
            phone = "0000000000",
            address = "Prueba"
        )

        database.clients().insert(client)

        val closedLoan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 8000L,
            currency = "DOP",
            periodicRate = "0.05",
            periods = 12,
            method = "FRENCH",
            status = "CLOSED"
        )

        insertLoanWithDueInstallment(closedLoan)

        val missingLoanPayment = PaymentEntity(
            operationId = "TEST-MISSING-001",
            loanId = "LOAN-NOT-FOUND",
            amountMinor = 1000L,
            reference = "Préstamo inexistente"
        )

        val closedLoanPayment = PaymentEntity(
            operationId = "TEST-CLOSED-001",
            loanId = closedLoan.id,
            amountMinor = 1000L,
            reference = "Préstamo cerrado"
        )

        assertEquals(
            PaymentPostResult.LOAN_NOT_FOUND,
            database.payments().postPayment(missingLoanPayment)
        )

        assertEquals(
            PaymentPostResult.LOAN_NOT_ACTIVE,
            database.payments().postPayment(closedLoanPayment)
        )

        val updatedLoan = database.payments().findLoan(closedLoan.id)

        assertEquals(8000L, updatedLoan?.balanceMinor)
        assertEquals(
            null,
            database.payments().findByOperationId("TEST-MISSING-001")
        )
        assertEquals(
            null,
            database.payments().findByOperationId("TEST-CLOSED-001")
        )
    }
    @Test
    fun simultaneousPaymentsCannotExceedLoanBalance() = runBlocking {

        val client = ClientEntity(
            fullName = "Cliente de concurrencia",
            documentNumber = "TEST-CONCURRENT-001",
            phone = "0000000000",
            address = "Prueba"
        )

        database.clients().insert(client)

        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 10000L,
            currency = "DOP",
            periodicRate = "0.05",
            periods = 12,
            method = "FRENCH"
        )

        insertLoanWithDueInstallment(loan)

        val payment1 = PaymentEntity(
            operationId = "TEST-CONCURRENT-001",
            loanId = loan.id,
            amountMinor = 7000L,
            reference = "Pago simultáneo 1"
        )

        val payment2 = PaymentEntity(
            operationId = "TEST-CONCURRENT-002",
            loanId = loan.id,
            amountMinor = 7000L,
            reference = "Pago simultáneo 2"
        )

        val results = listOf(
            async(Dispatchers.IO) {
                database.payments().postPayment(payment1)
            },
            async(Dispatchers.IO) {
                database.payments().postPayment(payment2)
            }
        ).awaitAll()

        val updatedLoan = database.payments().findLoan(loan.id)

        assertEquals(2, results.count { it == PaymentPostResult.POSTED })
        assertEquals(0, results.count { it == PaymentPostResult.EXCEEDS_BALANCE })
        assertEquals(0L, updatedLoan?.balanceMinor)
        assertEquals(4000L, database.customerCredits().getBalance(client.id, "DOP"))
    }
        @Test
    fun customerCreditPaymentUpdatesLoanAndCreditAtomically() = runBlocking {

        val client = ClientEntity(
            fullName = "Cliente crédito seguro",
            documentNumber = "CREDIT-SAFE-001",
            phone = "0000000000",
            address = "Prueba"
        )

        database.clients().insert(client)

        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 10000L,
            currency = "DOP",
            periodicRate = "0.05",
            periods = 12,
            method = "FRENCH"
        )

        insertLoanWithDueInstallment(loan)

        database.customerCredits().insert(
            CustomerCreditMovementEntity(
                operationId = "CREDIT-SAFE-001",
                clientId = client.id,
                loanId = loan.id,
                currency = "DOP",
                amountMinor = 5000L,
                reference = "Crédito inicial"
            )
        )

        val payment = PaymentEntity(
            operationId = "PAYMENT-CREDIT-SAFE-001",
            loanId = loan.id,
            amountMinor = 3000L,
            reference = "Pago con crédito"
        )

        val result = database.postPaymentWithCustomerCredit(payment)

        val updatedLoan = database.loans().findById(loan.id)

        val creditBalance = database.customerCredits()
            .getBalance(client.id, "DOP")

        assertEquals(CreditPaymentResult.POSTED, result)
        assertEquals(7000L, updatedLoan?.balanceMinor)
        assertEquals(2000L, creditBalance)

        assertEquals(
            payment.operationId,
            database.payments().findByOperationId(payment.operationId)?.operationId
        )
    }
        @Test
    fun insufficientCustomerCreditDoesNotChangeLoanOrCreatePayment() = runBlocking {

        val client = ClientEntity(
            fullName = "Cliente crédito insuficiente",
            documentNumber = "CREDIT-LOW-001",
            phone = "0000000000",
            address = "Prueba"
        )

        database.clients().insert(client)

        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 10000L,
            currency = "DOP",
            periodicRate = "0.05",
            periods = 12,
            method = "FRENCH"
        )

        insertLoanWithDueInstallment(loan)

        database.customerCredits().insert(
            CustomerCreditMovementEntity(
                operationId = "CREDIT-LOW-001",
                clientId = client.id,
                loanId = loan.id,
                currency = "DOP",
                amountMinor = 1000L,
                reference = "Crédito disponible"
            )
        )

        val payment = PaymentEntity(
            operationId = "PAYMENT-LOW-001",
            loanId = loan.id,
            amountMinor = 3000L,
            reference = "Intento de pago"
        )

        val result = database.postPaymentWithCustomerCredit(payment)

        val updatedLoan = database.loans().findById(loan.id)

        val creditBalance = database.customerCredits()
            .getBalance(client.id, "DOP")

        assertEquals(
            CreditPaymentResult.INSUFFICIENT_CREDIT,
            result
        )

        assertEquals(10000L, updatedLoan?.balanceMinor)
        assertEquals(1000L, creditBalance)

        assertEquals(
            null,
            database.payments().findByOperationId(payment.operationId)
        )
    }
        @Test
    fun duplicateCustomerCreditPaymentDoesNotDeductCreditTwice() = runBlocking {

        val client = ClientEntity(
            fullName = "Cliente crédito duplicado",
            documentNumber = "CREDIT-DUP-001",
            phone = "0000000000",
            address = "Prueba"
        )

        database.clients().insert(client)

        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 10000L,
            currency = "DOP",
            periodicRate = "0.05",
            periods = 12,
            method = "FRENCH"
        )

        insertLoanWithDueInstallment(loan)

        database.customerCredits().insert(
            CustomerCreditMovementEntity(
                operationId = "CREDIT-DUP-001",
                clientId = client.id,
                loanId = loan.id,
                currency = "DOP",
                amountMinor = 5000L,
                reference = "Crédito inicial"
            )
        )

        val payment = PaymentEntity(
            operationId = "PAYMENT-DUP-CREDIT-001",
            loanId = loan.id,
            amountMinor = 3000L,
            reference = "Pago duplicado"
        )

        val firstResult =
            database.postPaymentWithCustomerCredit(payment)

        val secondResult =
            database.postPaymentWithCustomerCredit(payment)

        val updatedLoan =
            database.loans().findById(loan.id)

        val creditBalance =
            database.customerCredits().getBalance(client.id, "DOP")

        assertEquals(CreditPaymentResult.POSTED, firstResult)
        assertEquals(CreditPaymentResult.DUPLICATE, secondResult)
        assertEquals(7000L, updatedLoan?.balanceMinor)
        assertEquals(2000L, creditBalance)
    }
        @Test
    fun customerCreditCannotPayLoanInDifferentCurrency() = runBlocking {

        val client = ClientEntity(
            fullName = "Cliente monedas diferentes",
            documentNumber = "CREDIT-CURRENCY-001",
            phone = "0000000000",
            address = "Prueba"
        )

        database.clients().insert(client)

        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 10000L,
            currency = "USD",
            periodicRate = "0.05",
            periods = 12,
            method = "FRENCH"
        )

        insertLoanWithDueInstallment(loan)

        database.customerCredits().insert(
            CustomerCreditMovementEntity(
                operationId = "CREDIT-DOP-001",
                clientId = client.id,
                loanId = loan.id,
                currency = "DOP",
                amountMinor = 5000L,
                reference = "Crédito en pesos"
            )
        )

        val payment = PaymentEntity(
            operationId = "PAYMENT-CURRENCY-001",
            loanId = loan.id,
            amountMinor = 3000L,
            reference = "Intento de pago en USD"
        )

        val result =
            database.postPaymentWithCustomerCredit(payment)

        val updatedLoan =
            database.loans().findById(loan.id)

        val creditBalance =
            database.customerCredits().getBalance(client.id, "DOP")

        assertEquals(
            CreditPaymentResult.INSUFFICIENT_CREDIT,
            result
        )

        assertEquals(10000L, updatedLoan?.balanceMinor)
        assertEquals(5000L, creditBalance)

        assertEquals(
            null,
            database.payments().findByOperationId(payment.operationId)
        )
    }
        @Test
    fun customerCreditCannotPayClosedLoan() = runBlocking {

        val client = ClientEntity(
            fullName = "Cliente préstamo cerrado",
            documentNumber = "CREDIT-CLOSED-001",
            phone = "0000000000",
            address = "Prueba"
        )

        database.clients().insert(client)

        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 8000L,
            currency = "DOP",
            periodicRate = "0.05",
            periods = 12,
            method = "FRENCH",
            status = "CLOSED"
        )

        insertLoanWithDueInstallment(loan)

        database.customerCredits().insert(
            CustomerCreditMovementEntity(
                operationId = "CREDIT-CLOSED-001",
                clientId = client.id,
                loanId = loan.id,
                currency = "DOP",
                amountMinor = 5000L,
                reference = "Crédito disponible"
            )
        )

        val payment = PaymentEntity(
            operationId = "PAYMENT-CLOSED-001",
            loanId = loan.id,
            amountMinor = 3000L,
            reference = "Intento de pago"
        )

        val result =
            database.postPaymentWithCustomerCredit(payment)

        val updatedLoan =
            database.loans().findById(loan.id)

        val creditBalance =
            database.customerCredits().getBalance(client.id, "DOP")

        assertEquals(
            CreditPaymentResult.LOAN_NOT_ACTIVE,
            result
        )

        assertEquals(8000L, updatedLoan?.balanceMinor)
        assertEquals(5000L, creditBalance)

        assertEquals(
            null,
            database.payments().findByOperationId(payment.operationId)
        )
    }
        @Test
    fun customerCreditPaymentCannotExceedLoanBalance() = runBlocking {

        val client = ClientEntity(
            fullName = "Cliente exceso de crédito",
            documentNumber = "CREDIT-EXCESS-001",
            phone = "0000000000",
            address = "Prueba"
        )

        database.clients().insert(client)

        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 2000L,
            currency = "DOP",
            periodicRate = "0.05",
            periods = 12,
            method = "FRENCH"
        )

        insertLoanWithDueInstallment(loan)

        database.customerCredits().insert(
            CustomerCreditMovementEntity(
                operationId = "CREDIT-EXCESS-001",
                clientId = client.id,
                loanId = loan.id,
                currency = "DOP",
                amountMinor = 5000L,
                reference = "Crédito disponible"
            )
        )

        val payment = PaymentEntity(
            operationId = "PAYMENT-EXCESS-CREDIT-001",
            loanId = loan.id,
            amountMinor = 3000L,
            reference = "Intento de pago excesivo"
        )

        val result =
            database.postPaymentWithCustomerCredit(payment)

        val updatedLoan =
            database.loans().findById(loan.id)

        val creditBalance =
            database.customerCredits().getBalance(client.id, "DOP")

        assertEquals(CreditPaymentResult.POSTED, result)
        assertEquals(0L, updatedLoan?.balanceMinor)
        assertEquals(3000L, creditBalance)
        assertEquals(payment.operationId, database.payments().findByOperationId(payment.operationId)?.operationId)
    }
    @Test
    fun untouchedLegacyLoanRebuildsItsScheduleBeforePosting() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente legado nuevo",
            documentNumber = "LEGACY-NEW-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)
        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 10000L,
            currency = "DOP",
            periodicRate = "0.00",
            periods = 2,
            method = "FRANCES",
            frequency = "MONTHLY",
            firstDueDate = LocalDate.now().minusDays(1).toString()
        )
        database.loans().insert(loan)

        val result = database.payments().postPayment(
            PaymentEntity(
                operationId = "LEGACY-NEW-PAY-001",
                loanId = loan.id,
                amountMinor = 1000L,
                reference = "Primer pago tras reconstrucción"
            )
        )

        assertEquals(PaymentPostResult.POSTED, result)
        assertEquals(2, database.installments().findForLoan(loan.id).size)
        assertEquals(9000L, database.loans().findById(loan.id)?.balanceMinor)
    }

    @Test
    fun legacyLoanWithHistoricalPaymentsRequiresReconciliation() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente legado histórico",
            documentNumber = "LEGACY-HISTORY-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)
        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 9000L,
            currency = "DOP",
            periodicRate = "0.05",
            periods = 12,
            method = "FRANCES",
            firstDueDate = LocalDate.now().minusDays(1).toString()
        )
        database.loans().insert(loan)
        database.payments().insert(
            PaymentEntity(
                operationId = "LEGACY-HISTORY-OLD-001",
                loanId = loan.id,
                amountMinor = 1000L,
                reference = "Pago histórico sin distribución"
            )
        )

        val result = database.payments().postPayment(
            PaymentEntity(
                operationId = "LEGACY-HISTORY-NEW-001",
                loanId = loan.id,
                amountMinor = 500L,
                reference = "Nuevo intento"
            )
        )

        assertEquals(PaymentPostResult.LEGACY_RECONCILIATION_REQUIRED, result)
        assertEquals(0, database.installments().findForLoan(loan.id).size)
        assertEquals(9000L, database.loans().findById(loan.id)?.balanceMinor)
        assertEquals(null, database.payments().findByOperationId("LEGACY-HISTORY-NEW-001"))
    }

    @Test
    fun paymentAllocationAuditsOldestInstallmentAndInterestBeforePrincipal() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente auditoría de cuotas",
            documentNumber = "AUDIT-ALLOC-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)
        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 1600L,
            balanceMinor = 1600L,
            currency = "DOP",
            periodicRate = "0.00",
            periods = 2,
            method = "FRANCES"
        )
        database.loans().insert(loan)
        database.installments().insertAll(
            listOf(
                LoanInstallmentEntity(
                    loanId = loan.id, number = 1,
                    dueDate = LocalDate.now().minusDays(2).toString(),
                    principalMinor = 800L, interestMinor = 200L,
                    totalMinor = 1000L, remainingPrincipalMinor = 800L
                ),
                LoanInstallmentEntity(
                    loanId = loan.id, number = 2,
                    dueDate = LocalDate.now().minusDays(1).toString(),
                    principalMinor = 800L, interestMinor = 200L,
                    totalMinor = 1000L, remainingPrincipalMinor = 800L
                )
            )
        )

        val payment = PaymentEntity(
            operationId = "AUDIT-ALLOC-PAY-001",
            loanId = loan.id,
            amountMinor = 1200L,
            reference = "Pago parcial para auditoría"
        )
        assertEquals(PaymentPostResult.POSTED, database.payments().postPayment(payment))

        val allocations = database.paymentAllocations().findForPayment(payment.operationId)
        val installments = database.installments().findForLoan(loan.id)
        val updatedLoan = database.loans().findById(loan.id)

        assertEquals(2, allocations.size)
        assertEquals(1, allocations[0].installmentNumber)
        assertEquals(200L, allocations[0].interestPaidMinor)
        assertEquals(800L, allocations[0].principalPaidMinor)
        assertEquals(2, allocations[1].installmentNumber)
        assertEquals(200L, allocations[1].interestPaidMinor)
        assertEquals(0L, allocations[1].principalPaidMinor)
        assertEquals("PAID", installments[0].status)
        assertEquals("PARTIAL", installments[1].status)
        // Keep the installment-level remaining principal in sync with posted allocation.
        assertEquals(0L, installments[0].remainingPrincipalMinor)
        assertEquals(800L, installments[1].remainingPrincipalMinor)
        assertEquals(800L, updatedLoan?.balanceMinor)
        assertEquals(0L, database.customerCredits().getBalance(client.id, "DOP"))
    }


    @Test
    fun legacyScheduleStoresRemainingPrincipalPerInstallmentNotRunningLoanBalance() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente calendario legado",
            documentNumber = "LEGACY-SCHEDULE-PRINCIPAL-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)
        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 100000L,
            balanceMinor = 100000L,
            currency = "DOP",
            periodicRate = "0.05",
            periods = 3,
            method = "FRENCH",
            firstDueDate = LocalDate.now().plusDays(10).toString()
        )
        database.loans().insert(loan)

        assertEquals(null, database.payments().ensureLegacySchedule(loan))

        val installments = database.installments().findForLoan(loan.id)
        assertEquals(3, installments.size)
        assertTrue(installments.all { row ->
            row.remainingPrincipalMinor == row.principalMinor &&
                row.paidPrincipalMinor == 0L
        })
        assertEquals(100000L, installments.sumOf { it.principalMinor })
    }

    @Test
    fun futureInstallmentPaymentIsPreservedAsCustomerCredit() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente pago anticipado",
            documentNumber = "ADVANCE-PAY-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)

        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 10000L,
            currency = "DOP",
            periodicRate = "0.00",
            periods = 1,
            method = "FRANCES"
        )
        database.loans().insert(loan)
        database.installments().insertAll(
            listOf(
                LoanInstallmentEntity(
                    loanId = loan.id,
                    number = 1,
                    dueDate = LocalDate.now().plusDays(5).toString(),
                    principalMinor = 10000L,
                    interestMinor = 0L,
                    totalMinor = 10000L,
                    remainingPrincipalMinor = 10000L
                )
            )
        )

        val payment = PaymentEntity(
            operationId = "ADVANCE-PAYMENT-001",
            loanId = loan.id,
            amountMinor = 1500L,
            reference = "Pago recibido antes del vencimiento"
        )
        val result = database.payments().postPayment(payment)

        assertEquals(PaymentPostResult.POSTED, result)
        assertEquals(payment.operationId, database.payments().findByOperationId(payment.operationId)?.operationId)
        assertEquals(10000L, database.loans().findById(loan.id)?.balanceMinor)
        assertEquals(1500L, database.customerCredits().getBalance(client.id, "DOP"))
        assertEquals(0, database.paymentAllocations().findForPayment(payment.operationId).size)

        val installment = database.installments().findForLoan(loan.id).single()
        assertEquals(0L, installment.paidPrincipalMinor)
        assertEquals(10000L, installment.remainingPrincipalMinor)
        assertEquals("PENDING", installment.status)
    }

    @Test
    fun creditUsedBeforeInstallmentDueDateRemainsAvailableUntilContractualDueDate() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente crédito anticipado",
            documentNumber = "CREDIT-ADVANCE-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)

        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 10000L,
            currency = "DOP",
            periodicRate = "0.00",
            periods = 1,
            method = "FRENCH"
        )
        database.loans().insert(loan)
        database.installments().insertAll(
            listOf(
                LoanInstallmentEntity(
                    loanId = loan.id,
                    number = 1,
                    dueDate = LocalDate.now().plusDays(5).toString(),
                    principalMinor = 10000L,
                    interestMinor = 0L,
                    totalMinor = 10000L,
                    remainingPrincipalMinor = 10000L
                )
            )
        )
        database.customerCredits().insert(
            CustomerCreditMovementEntity(
                operationId = "CREDIT-ADVANCE-OPENING-001",
                clientId = client.id,
                loanId = loan.id,
                currency = "DOP",
                amountMinor = 5000L,
                reference = "Crédito disponible antes del vencimiento"
            )
        )

        val payment = PaymentEntity(
            operationId = "CREDIT-ADVANCE-PAYMENT-001",
            loanId = loan.id,
            amountMinor = 1500L,
            reference = "Aplicación anticipada de crédito"
        )
        val result = database.postPaymentWithCustomerCredit(payment)

        assertEquals(CreditPaymentResult.POSTED, result)
        assertEquals(10000L, database.loans().findById(loan.id)?.balanceMinor)
        assertEquals(5000L, database.customerCredits().getBalance(client.id, "DOP"))
        assertEquals(0, database.paymentAllocations().findForPayment(payment.operationId).size)
        assertEquals(payment.operationId, database.payments().findByOperationId(payment.operationId)?.operationId)

        val installment = database.installments().findForLoan(loan.id).single()
        assertEquals(0L, installment.paidPrincipalMinor)
        assertEquals(10000L, installment.remainingPrincipalMinor)
        assertEquals("PENDING", installment.status)
    }

    @Test
    fun creditDebitConflictRollsBackPaymentAndLoanChanges() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente atomicidad crédito",
            documentNumber = "CREDIT-ROLLBACK-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)
        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 10000L,
            currency = "DOP",
            periodicRate = "0.05",
            periods = 12,
            method = "FRENCH"
        )
        insertLoanWithDueInstallment(loan)

        val payment = PaymentEntity(
            operationId = "PAYMENT-CREDIT-ROLLBACK-001",
            loanId = loan.id,
            amountMinor = 3000L,
            reference = "Pago sujeto a rollback"
        )
        val conflictingDebitId = "PAYMENT-CREDIT-${payment.operationId}"
        database.customerCredits().insert(
            CustomerCreditMovementEntity(
                operationId = conflictingDebitId,
                clientId = client.id,
                loanId = loan.id,
                currency = "DOP",
                amountMinor = 5000L,
                reference = "Movimiento preexistente con ID conflictivo"
            )
        )

        try {
            database.postPaymentWithCustomerCredit(payment)
            throw AssertionError("El conflicto del débito debe abortar la transacción")
        } catch (_: IllegalStateException) {
            // El fallo esperado debe revertir el pago y la actualización del préstamo.
        }

        assertEquals(10000L, database.loans().findById(loan.id)?.balanceMinor)
        assertEquals(null, database.payments().findByOperationId(payment.operationId))
        assertEquals(
            5000L,
            database.customerCredits().getBalance(client.id, "DOP")
        )
        assertEquals(
            null,
            database.customerCredits().findMovement("PAYMENT-EXCESS-${payment.operationId}")
        )
    }

    @Test
    fun concurrentCustomerCreditDebitsCannotOverdrawLedger() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente crédito concurrente",
            documentNumber = "CREDIT-CONCURRENT-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)

        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 10000L,
            currency = "DOP",
            periodicRate = "0.00",
            periods = 1,
            method = "FRENCH"
        )
        database.loans().insert(loan)
        database.customerCredits().insert(
            CustomerCreditMovementEntity(
                operationId = "CREDIT-CONCURRENT-OPENING",
                clientId = client.id,
                loanId = loan.id,
                currency = "DOP",
                amountMinor = 5000L,
                reference = "Saldo inicial de prueba"
            )
        )

        val results = listOf(
            async(Dispatchers.IO) {
                database.customerCredits().applyCredit(
                    operationId = "CREDIT-CONCURRENT-DEBIT-1",
                    clientId = client.id,
                    loanId = loan.id,
                    currency = "DOP",
                    amountMinor = 4000L,
                    reference = "Primer débito concurrente"
                )
            },
            async(Dispatchers.IO) {
                database.customerCredits().applyCredit(
                    operationId = "CREDIT-CONCURRENT-DEBIT-2",
                    clientId = client.id,
                    loanId = loan.id,
                    currency = "DOP",
                    amountMinor = 4000L,
                    reference = "Segundo débito concurrente"
                )
            }
        ).awaitAll()

        assertEquals(1, results.count { it == CustomerCreditResult.APPLIED })
        assertEquals(1, results.count { it == CustomerCreditResult.INSUFFICIENT_CREDIT })
        assertEquals(1000L, database.customerCredits().getBalance(client.id, "DOP"))
    }


    @Test
    fun validPaymentReversalRestoresLoanAndInstallmentExactlyOnce() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente reverso",
            documentNumber = "TEST-REVERSAL-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)

        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 10000L,
            currency = "DOP",
            periodicRate = "0",
            periods = 1,
            method = "FRENCH"
        )
        insertLoanWithDueInstallment(loan)

        val admin = StaffAccountEntity(
            id = "REVERSAL-ADMIN-001",
            username = "reversal-admin",
            displayName = "Administrador de prueba",
            role = "ADMINISTRATOR",
            passwordAlgorithm = "PBKDF2_SHA256_V1",
            passwordIterations = 210000,
            passwordSaltBase64 = "c2FsdA==",
            passwordHashBase64 = "aGFzaA=="
        )
        database.staffAccounts().insert(admin)

        val payment = PaymentEntity(
            operationId = "PAYMENT-REVERSAL-INTEGRATION-001",
            loanId = loan.id,
            amountMinor = 1000L,
            reference = "Pago de prueba para reverso"
        )
        assertEquals(PaymentPostResult.POSTED, database.payments().postPayment(payment))
        assertEquals(9000L, database.loans().findById(loan.id)?.balanceMinor)

        assertEquals(
            PaymentReversalResult.REVERSED,
            database.reversePayment(
                operationId = payment.operationId,
                actorStaffId = admin.id,
                actorUsername = admin.username,
                reason = "Prueba de reverso integrado"
            )
        )
        assertEquals(10000L, database.loans().findById(loan.id)?.balanceMinor)

        val installment = database.installments().findForLoan(loan.id).single()
        assertEquals(0L, installment.paidPrincipalMinor)
        assertEquals(0L, installment.paidInterestMinor)
        assertEquals("PENDING", installment.status)

        assertEquals(
            PaymentReversalResult.ALREADY_REVERSED,
            database.reversePayment(
                operationId = payment.operationId,
                actorStaffId = admin.id,
                actorUsername = admin.username,
                reason = "Intento duplicado"
            )
        )
    }



    @Test
    fun reversalUsesInsertionOrderWhenPaymentsShareTheSameTimestamp() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente pagos mismo instante",
            documentNumber = "REVERSAL-SAME-TIME-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)
        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 10000L,
            currency = "DOP",
            periodicRate = "0",
            periods = 1,
            method = "FRENCH"
        )
        insertLoanWithDueInstallment(loan)
        val admin = StaffAccountEntity(
            id = "REVERSAL-SAME-TIME-ADMIN",
            username = "reversal-same-time-admin",
            displayName = "Admin prueba orden",
            role = "ADMINISTRATOR",
            passwordAlgorithm = "PBKDF2_SHA256_V1",
            passwordIterations = 210000,
            passwordSaltBase64 = "c2FsdA==",
            passwordHashBase64 = "aGFzaA=="
        )
        database.staffAccounts().insert(admin)

        val sharedTimestamp = 1_800_000_000_000L
        val firstPayment = PaymentEntity(
            operationId = "REVERSAL-SAME-TIME-FIRST",
            loanId = loan.id,
            amountMinor = 1000L,
            reference = "Primer pago",
            createdAt = sharedTimestamp
        )
        val secondPayment = PaymentEntity(
            operationId = "REVERSAL-SAME-TIME-SECOND",
            loanId = loan.id,
            amountMinor = 1500L,
            reference = "Segundo pago",
            createdAt = sharedTimestamp
        )

        assertEquals(PaymentPostResult.POSTED, database.payments().postPayment(firstPayment))
        assertEquals(PaymentPostResult.POSTED, database.payments().postPayment(secondPayment))
        assertEquals(7500L, database.loans().findById(loan.id)?.balanceMinor)

        assertEquals(
            PaymentReversalResult.REVERSED,
            database.reversePayment(
                operationId = secondPayment.operationId,
                actorStaffId = admin.id,
                actorUsername = admin.username,
                reason = "Reverso del segundo pago"
            )
        )
        assertEquals(9000L, database.loans().findById(loan.id)?.balanceMinor)
        val installment = database.installments().findForLoan(loan.id).single()
        assertEquals(1000L, installment.paidPrincipalMinor)
        assertEquals(9000L, installment.remainingPrincipalMinor)
        assertEquals("PARTIAL", installment.status)

        assertEquals(
            PaymentReversalResult.LATER_PAYMENT_EXISTS,
            database.reversePayment(
                operationId = firstPayment.operationId,
                actorStaffId = admin.id,
                actorUsername = admin.username,
                reason = "No debe revertir el primer pago"
            )
        )
        assertEquals(9000L, database.loans().findById(loan.id)?.balanceMinor)
    }

    @Test
    fun reversalIsBlockedEvenWhenPromiseLinkAmountIsZero() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente vínculo promesa",
            documentNumber = "TEST-PROMISE-LINK-ZERO-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)
        val loan = LoanEntity(
            clientId = client.id, principalMinor = 10000L, balanceMinor = 10000L,
            currency = "DOP", periodicRate = "0", periods = 1, method = "FRENCH"
        )
        insertLoanWithDueInstallment(loan)
        val admin = StaffAccountEntity(
            id = "PROMISE-LINK-ADMIN-001", username = "promise-link-admin",
            displayName = "Admin de prueba", role = "ADMINISTRATOR",
            passwordAlgorithm = "PBKDF2_SHA256_V1", passwordIterations = 210000,
            passwordSaltBase64 = "c2FsdA==", passwordHashBase64 = "aGFzaA=="
        )
        database.staffAccounts().insert(admin)
        val payment = PaymentEntity(
            operationId = "PROMISE-LINK-PAYMENT-ZERO-001", loanId = loan.id,
            amountMinor = 1000L, reference = "Pago con vínculo"
        )
        assertEquals(PaymentPostResult.POSTED, database.payments().postPayment(payment))
        val promise = PromiseToPayEntity(
            promiseId = "PROMISE-LINK-ZERO-001", loanId = loan.id, clientId = client.id,
            collectorId = admin.id, promisedAmountMinor = 1000L, currency = "DOP",
            promisedDate = LocalDate.now().toString()
        )
        database.promisesToPay().insert(promise)
        database.promisePaymentLinks().insert(
            PromisePaymentLinkEntity(
                promiseId = promise.promiseId, operationId = payment.operationId,
                amountMinor = 0L, linkedByStaffId = admin.id
            )
        )
        assertEquals(
            PaymentReversalResult.PAYMENT_LINKED_TO_PROMISE,
            database.reversePayment(payment.operationId, admin.id, admin.username, "Prueba")
        )
        assertEquals(9000L, database.loans().findById(loan.id)?.balanceMinor)
        assertEquals(1000L, database.installments().findForLoan(loan.id).single().paidPrincipalMinor)
    }

    @Test
    fun reversalOfCreditFundedPaymentRestoresCustomerCreditAndLoanAtomically() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente reverso crédito",
            documentNumber = "TEST-REVERSAL-CREDIT-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)
        val loan = LoanEntity(
            clientId = client.id, principalMinor = 10000L, balanceMinor = 10000L,
            currency = "DOP", periodicRate = "0", periods = 1, method = "FRENCH"
        )
        insertLoanWithDueInstallment(loan)
        val admin = StaffAccountEntity(
            id = "REVERSAL-CREDIT-ADMIN-001", username = "reversal-credit-admin",
            displayName = "Admin reverso crédito", role = "ADMINISTRATOR",
            passwordAlgorithm = "PBKDF2_SHA256_V1", passwordIterations = 210000,
            passwordSaltBase64 = "c2FsdA==", passwordHashBase64 = "aGFzaA=="
        )
        database.staffAccounts().insert(admin)
        database.customerCredits().insert(
            CustomerCreditMovementEntity(
                operationId = "REVERSAL-CREDIT-OPENING-001",
                clientId = client.id,
                loanId = loan.id,
                currency = "DOP",
                amountMinor = 2000L,
                reference = "Crédito inicial del cliente"
            )
        )
        val payment = PaymentEntity(
            operationId = "REVERSAL-CREDIT-PAYMENT-001",
            loanId = loan.id,
            amountMinor = 1000L,
            reference = "Pago financiado con crédito"
        )

        assertEquals(
            CreditPaymentResult.POSTED,
            database.postPaymentWithCustomerCredit(payment)
        )
        assertEquals(9000L, database.loans().findById(loan.id)?.balanceMinor)
        assertEquals(1000L, database.customerCredits().getBalance(client.id, "DOP"))
        assertEquals(9000L, database.installments().findForLoan(loan.id).single().remainingPrincipalMinor)

        assertEquals(
            PaymentReversalResult.REVERSED,
            database.reversePayment(
                operationId = payment.operationId,
                actorStaffId = admin.id,
                actorUsername = admin.username,
                reason = "Reverso de prueba del crédito aplicado"
            )
        )
        assertEquals(10000L, database.loans().findById(loan.id)?.balanceMinor)
        assertEquals(2000L, database.customerCredits().getBalance(client.id, "DOP"))
        val installment = database.installments().findForLoan(loan.id).single()
        assertEquals(0L, installment.paidPrincipalMinor)
        assertEquals("PENDING", installment.status)
        assertEquals(
            -1000L,
            database.customerCredits().findMovement("PAYMENT-CREDIT-${payment.operationId}")?.amountMinor
        )
        assertEquals(
            1000L,
            database.customerCredits().findMovement("PAYMENT-REVERSAL-RESTORE-${payment.operationId}")?.amountMinor
        )
    }



    @Test
    fun cashLoanPaymentPostsFinancialAllocationAndCashReceiptAtomically() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente cobro en caja",
            documentNumber = "CASH-LOAN-PAYMENT-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)
        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 10000L,
            currency = "DOP",
            periodicRate = "0",
            periods = 1,
            method = "FRENCH"
        )
        insertLoanWithDueInstallment(loan)
        val session = CashSessionEntity(
            sessionId = "CASH-LOAN-SESSION-001",
            staffId = "CASH-LOAN-STAFF-001",
            currency = "DOP",
            openingMinor = 2000L,
            openedAt = 1_800_000_300_000L
        )
        database.openCashSession(session)

        val payment = PaymentEntity(
            operationId = "CASH-LOAN-PAYMENT-OP-001",
            loanId = loan.id,
            amountMinor = 2500L,
            reference = "Recibo integrado caja",
            createdAt = session.openedAt + 1_000L
        )
        assertEquals(
            PaymentPostResult.POSTED,
            database.postCashLoanPayment(payment, session.sessionId, session.staffId)
        )

        assertEquals(7500L, database.loans().findById(loan.id)?.balanceMinor)
        assertEquals(payment.operationId, database.payments().findByOperationId(payment.operationId)?.operationId)
        val allocation = database.paymentAllocations().findForPayment(payment.operationId).single()
        assertEquals(2500L, allocation.principalPaidMinor)
        val receipt = database.cashSessions().findMovementByOperation("CASH-PAY-" + payment.operationId)
        assertEquals("CASH_IN", receipt?.type)
        assertEquals(2500L, receipt?.amountMinor)
        assertEquals(session.sessionId, receipt?.sessionId)
        val reconciliation = database.cashSessions().observeCashReconciliation().first()
            .single { it.sessionId == session.sessionId }
        assertEquals(4500L, reconciliation.expectedCashMinor)
    }

    @Test
    fun cashLoanPaymentWithWrongCurrencyLeavesPaymentAndCashUnchanged() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente moneda distinta",
            documentNumber = "CASH-LOAN-CURRENCY-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)
        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 10000L,
            currency = "USD",
            periodicRate = "0",
            periods = 1,
            method = "FRENCH"
        )
        insertLoanWithDueInstallment(loan)
        val session = CashSessionEntity(
            sessionId = "CASH-LOAN-WRONG-CURRENCY-001",
            staffId = "CASH-LOAN-STAFF-002",
            currency = "DOP",
            openingMinor = 3000L,
            openedAt = 1_800_000_400_000L
        )
        database.openCashSession(session)
        val payment = PaymentEntity(
            operationId = "CASH-LOAN-WRONG-CURRENCY-PAY-001",
            loanId = loan.id,
            amountMinor = 1000L,
            reference = "No debe aceptar moneda distinta"
        )

        assertEquals(
            PaymentPostResult.INVALID_SCHEDULE,
            database.postCashLoanPayment(payment, session.sessionId, session.staffId)
        )
        assertEquals(null, database.payments().findByOperationId(payment.operationId))
        assertEquals(10000L, database.loans().findById(loan.id)?.balanceMinor)
        assertEquals(null, database.cashSessions().findMovementByOperation("CASH-PAY-" + payment.operationId))
        val reconciliation = database.cashSessions().observeCashReconciliation().first()
            .single { it.sessionId == session.sessionId }
        assertEquals(3000L, reconciliation.expectedCashMinor)
    }


    @Test
    fun cashLoanPaymentCannotUseAnotherEmployeesOpenCashSession() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente caja de otro empleado",
            documentNumber = "CASH-LOAN-ACTOR-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)
        val loan = LoanEntity(
            clientId = client.id,
            principalMinor = 10000L,
            balanceMinor = 10000L,
            currency = "DOP",
            periodicRate = "0",
            periods = 1,
            method = "FRENCH"
        )
        insertLoanWithDueInstallment(loan)
        val session = CashSessionEntity(
            sessionId = "CASH-LOAN-OTHER-STAFF-001",
            staffId = "CASH-LOAN-OWNER-001",
            currency = "DOP",
            openingMinor = 4000L,
            openedAt = 1_800_000_500_000L
        )
        database.openCashSession(session)
        val payment = PaymentEntity(
            operationId = "CASH-LOAN-OTHER-STAFF-PAY-001",
            loanId = loan.id,
            amountMinor = 1500L,
            reference = "Intento de usar caja ajena"
        )

        assertEquals(
            PaymentPostResult.INVALID_SCHEDULE,
            database.postCashLoanPayment(payment, session.sessionId, "CASH-LOAN-ATTACKER-001")
        )
        assertEquals(null, database.payments().findByOperationId(payment.operationId))
        assertEquals(10000L, database.loans().findById(loan.id)?.balanceMinor)
        assertEquals(null, database.cashSessions().findMovementByOperation("CASH-PAY-" + payment.operationId))
        val reconciliation = database.cashSessions().observeCashReconciliation().first()
            .single { it.sessionId == session.sessionId }
        assertEquals(4000L, reconciliation.expectedCashMinor)
    }


    @Test
    fun reversalRejectsCustomerCreditDebitThatDoesNotMatchPaymentAmount() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente ledger crédito alterado",
            documentNumber = "TEST-REVERSAL-CREDIT-MISMATCH-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)
        val loan = LoanEntity(
            clientId = client.id, principalMinor = 10000L, balanceMinor = 10000L,
            currency = "DOP", periodicRate = "0", periods = 1, method = "FRENCH"
        )
        insertLoanWithDueInstallment(loan)
        val admin = StaffAccountEntity(
            id = "REVERSAL-CREDIT-MISMATCH-ADMIN", username = "reversal-credit-mismatch-admin",
            displayName = "Admin prueba ledger", role = "ADMINISTRATOR",
            passwordAlgorithm = "PBKDF2_SHA256_V1", passwordIterations = 210000,
            passwordSaltBase64 = "c2FsdA==", passwordHashBase64 = "aGFzaA=="
        )
        database.staffAccounts().insert(admin)
        database.customerCredits().insert(
            CustomerCreditMovementEntity(
                operationId = "REVERSAL-CREDIT-MISMATCH-OPENING",
                clientId = client.id, loanId = loan.id, currency = "DOP",
                amountMinor = 2000L, reference = "Crédito inicial"
            )
        )
        val payment = PaymentEntity(
            operationId = "REVERSAL-CREDIT-MISMATCH-PAYMENT",
            loanId = loan.id, amountMinor = 1000L, reference = "Pago con crédito"
        )
        assertEquals(CreditPaymentResult.POSTED, database.postPaymentWithCustomerCredit(payment))

        // Simulate a damaged ledger: the debit exists, but no longer equals the payment.
        database.openHelper.writableDatabase.execSQL(
            "UPDATE customer_credit_movements SET amountMinor = -500 WHERE operationId = ?",
            arrayOf("PAYMENT-CREDIT-" + payment.operationId)
        )

        assertEquals(
            PaymentReversalResult.INVALID_CREDIT_LEDGER,
            database.reversePayment(
                payment.operationId, admin.id, admin.username,
                "No debe revertir un débito inconsistente"
            )
        )
        assertEquals(9000L, database.loans().findById(loan.id)?.balanceMinor)
        assertEquals(-500L, database.customerCredits().findMovement(
            "PAYMENT-CREDIT-" + payment.operationId
        )?.amountMinor)
        assertEquals(null, database.paymentReversals().findByOriginalOperationId(payment.operationId))
    }


    @Test
    fun creditLedgerOverflowIsRejectedWithoutMutatingPaymentOrBalance() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente crédito desbordado",
            documentNumber = "TEST-CREDIT-OVERFLOW-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)
        val loan = LoanEntity(
            clientId = client.id, principalMinor = 10000L, balanceMinor = 10000L,
            currency = "DOP", periodicRate = "0", periods = 1, method = "FRENCH"
        )
        insertLoanWithDueInstallment(loan)
        database.customerCredits().insert(
            CustomerCreditMovementEntity(
                operationId = "TEST-CREDIT-OVERFLOW-A",
                clientId = client.id, loanId = loan.id, currency = "DOP",
                amountMinor = Long.MAX_VALUE, reference = "Movimiento de prueba"
            )
        )
        database.customerCredits().insert(
            CustomerCreditMovementEntity(
                operationId = "TEST-CREDIT-OVERFLOW-B",
                clientId = client.id, loanId = loan.id, currency = "DOP",
                amountMinor = 1L, reference = "Movimiento de prueba"
            )
        )

        val payment = PaymentEntity(
            operationId = "TEST-CREDIT-OVERFLOW-PAY",
            loanId = loan.id, amountMinor = 100L, reference = "Pago con saldo no representable"
        )
        assertEquals(
            CreditPaymentResult.INVALID_CREDIT_LEDGER,
            database.postPaymentWithCustomerCredit(payment)
        )
        assertEquals(null, database.payments().findByOperationId(payment.operationId))
        assertEquals(10000L, database.loans().findById(loan.id)?.balanceMinor)
        assertEquals(null, database.customerCredits().findMovement("PAYMENT-CREDIT-" + payment.operationId))
    }


    @Test
    fun promisePaymentTotalsRejectSignedLongOverflow() = runBlocking {
        val client = ClientEntity(
            fullName = "Cliente promesas overflow",
            documentNumber = "TEST-PROMISE-OVERFLOW-001",
            phone = "0000000000",
            address = "Prueba"
        )
        database.clients().insert(client)
        val loan = LoanEntity(
            clientId = client.id, principalMinor = 10000L, balanceMinor = 10000L,
            currency = "DOP", periodicRate = "0", periods = 1, method = "FRENCH"
        )
        insertLoanWithDueInstallment(loan)
        val collector = StaffAccountEntity(
            id = "PROMISE-OVERFLOW-COLLECTOR", username = "promise-overflow-collector",
            displayName = "Cobrador prueba", role = "COLLECTOR",
            passwordAlgorithm = "PBKDF2_SHA256_V1", passwordIterations = 210000,
            passwordSaltBase64 = "c2FsdA==", passwordHashBase64 = "aGFzaA=="
        )
        database.staffAccounts().insert(collector)
        val promiseA = PromiseToPayEntity(
            promiseId = "PROMISE-OVERFLOW-A", loanId = loan.id, clientId = client.id,
            collectorId = collector.id, promisedAmountMinor = Long.MAX_VALUE,
            currency = "DOP", promisedDate = LocalDate.now().toString()
        )
        val promiseB = promiseA.copy(promiseId = "PROMISE-OVERFLOW-B")
        database.promisesToPay().insert(promiseA)
        database.promisesToPay().insert(promiseB)
        val paymentA = PaymentEntity(
            operationId = "PROMISE-OVERFLOW-PAYMENT-A", loanId = loan.id,
            amountMinor = Long.MAX_VALUE, reference = "Pago prueba A"
        )
        val paymentB = PaymentEntity(
            operationId = "PROMISE-OVERFLOW-PAYMENT-B", loanId = loan.id,
            amountMinor = Long.MAX_VALUE, reference = "Pago prueba B"
        )
        database.payments().insert(paymentA)
        database.payments().insert(paymentB)

        database.promisePaymentLinks().insert(
            PromisePaymentLinkEntity(promiseA.promiseId, paymentA.operationId, Long.MAX_VALUE, collector.id)
        )
        database.promisePaymentLinks().insert(
            PromisePaymentLinkEntity(promiseA.promiseId, paymentB.operationId, 1L, collector.id)
        )
        database.promisePaymentLinks().insert(
            PromisePaymentLinkEntity(promiseB.promiseId, paymentA.operationId, 1L, collector.id)
        )

        val promiseOverflow = runCatching {
            database.promisePaymentLinks().sumForPromise(promiseA.promiseId)
        }.exceptionOrNull()
        val paymentOverflow = runCatching {
            database.promisePaymentLinks().sumForPayment(paymentA.operationId)
        }.exceptionOrNull()

        assertTrue(promiseOverflow is ArithmeticException)
        assertTrue(paymentOverflow is ArithmeticException)
    }


}
