package com.infinityloan.finance

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class ClientCollectionRiskBuilderTest {
    private val today = LocalDate.parse("2026-11-20")
    private fun installment(loan:String, client:String, days:Long, amount:Long=100, currency:String="DOP") =
        ClientCollectionRiskInput(loan,client,currency,today.minusDays(days),amount)
    private fun promise(id:String, client:String, days:Long) =
        PromiseToPayRecord(id,"loan-$id",client,"collector",100,"DOP",today.minusDays(days))

    @Test fun scoresRepeatDelinquencyAndMissedPromisesWithCurrencySeparation() {
        val result = ClientCollectionRiskBuilder.build(
            listOf(installment("l1","c1",40),installment("l2","c1",12,250,"USD"),installment("l3","c2",2)),
            listOf(promise("p1","c1",8)),today
        )
        assertEquals("c1",result.first().clientId)
        assertEquals(ClientCollectionRiskLevel.CRITICAL,result.first().riskLevel)
        assertEquals(2,result.first().overdueInstallments)
        assertEquals(2,result.first().overdueLoans)
        assertEquals(1,result.first().missedPromises)
        assertEquals(100L,result.first().overdueTotalsMinorByCurrency["DOP"])
        assertEquals(250L,result.first().overdueTotalsMinorByCurrency["USD"])
        assertEquals("c2",result.last().clientId)
    }

    @Test fun excludesPaidAndNotYetDueAndReturnsEmpty() {
        assertTrue(ClientCollectionRiskBuilder.build(emptyList(),emptyList(),today).isEmpty())
        val result=ClientCollectionRiskBuilder.build(listOf(installment("paid","c1",5,0),installment("future","c2",-2)),emptyList(),today)
        assertTrue(result.isEmpty())
    }

    @Test fun rejectsCurrencyTotalOverflowInsteadOfWrappingNegative() {
        val rows = listOf(
            installment("l1", "c1", 2, Long.MAX_VALUE),
            installment("l2", "c1", 1, 1)
        )
        assertThrows(ArithmeticException::class.java) {
            ClientCollectionRiskBuilder.build(rows, emptyList(), today)
        }
    }

    @Test fun capsRiskScoreAtOneHundredForLargeWorkload() {
        val rows = (1..8).map { installment("loan$it", "c1", 90) }
        val promises = (1..4).map { promise("p$it", "c1", 10) }
        val result = ClientCollectionRiskBuilder.build(rows, promises, today).single()
        assertEquals(100, result.riskScore)
        assertEquals(ClientCollectionRiskLevel.CRITICAL, result.riskLevel)
    }

    @Test fun rejectsInstallmentRowsThatAssignOneLoanToDifferentClientsOrCurrencies() {
        val inconsistentOwner = listOf(
            installment("same-loan", "client-a", 3, 100, "DOP"),
            installment("same-loan", "client-b", 2, 100, "DOP")
        )
        assertThrows(IllegalArgumentException::class.java) {
            ClientCollectionRiskBuilder.build(inconsistentOwner, emptyList(), today)
        }

        val inconsistentCurrency = listOf(
            installment("same-loan", "client-a", 3, 100, "DOP"),
            installment("same-loan", "client-a", 2, 100, "USD")
        )
        assertThrows(IllegalArgumentException::class.java) {
            ClientCollectionRiskBuilder.build(inconsistentCurrency, emptyList(), today)
        }
    }

    @Test fun rejectsMissedPromiseLinkedToDifferentClientOrCurrencyThanItsLoan() {
        val rows = listOf(installment("loan-1", "client-a", 5, 100, "DOP"))
        val wrongClient = PromiseToPayRecord(
            "promise-1", "loan-1", "client-b", "collector", 100, "DOP", today.minusDays(2)
        )
        assertThrows(IllegalArgumentException::class.java) {
            ClientCollectionRiskBuilder.build(rows, listOf(wrongClient), today)
        }

        val wrongCurrency = PromiseToPayRecord(
            "promise-2", "loan-1", "client-a", "collector", 100, "USD", today.minusDays(2)
        )
        assertThrows(IllegalArgumentException::class.java) {
            ClientCollectionRiskBuilder.build(rows, listOf(wrongCurrency), today)
        }
    }

    @Test fun rejectsInvalidInput() {
        try {
            ClientCollectionRiskBuilder.build(listOf(installment("l","c",1,currency="XXX")),emptyList(),today)
            fail("Expected invalid currency")
        } catch (_: IllegalArgumentException) {}
    }
}
