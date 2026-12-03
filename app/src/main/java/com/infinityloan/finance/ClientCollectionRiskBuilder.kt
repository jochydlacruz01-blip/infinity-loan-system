package com.infinityloan.finance

import java.time.LocalDate
import java.time.temporal.ChronoUnit

enum class ClientCollectionRiskLevel { CRITICAL, HIGH, MEDIUM, LOW }

data class ClientCollectionRiskInput(
    val loanId: String,
    val clientId: String,
    val currency: String,
    val dueDate: LocalDate,
    val unpaidMinor: Long
)

data class ClientCollectionRiskItem(
    val clientId: String,
    val riskLevel: ClientCollectionRiskLevel,
    val riskScore: Int,
    val overdueInstallments: Int,
    val overdueLoans: Int,
    val missedPromises: Int,
    val oldestOverdueDays: Long,
    val overdueTotalsMinorByCurrency: Map<String, Long>
)

/**
 * Explainable operational risk indicator. It does not predict default or replace
 * credit underwriting; it ranks current collection workload using overdue exposure
 * and broken open promises. Monetary balances are never mixed across currencies.
 */
object ClientCollectionRiskBuilder {
    private val currencies = setOf("DOP", "USD", "EUR")

    fun build(
        installments: Iterable<ClientCollectionRiskInput>,
        promises: Iterable<PromiseToPayRecord>,
        asOf: LocalDate
    ): List<ClientCollectionRiskItem> {
        val rows = installments.toList()
        rows.forEach {
            require(it.loanId.isNotBlank() && it.clientId.isNotBlank()) { "Préstamo y cliente obligatorios" }
            require(it.currency in currencies) { "Moneda no admitida: ${it.currency}" }
            require(it.unpaidMinor >= 0) { "Saldo pendiente inválido" }
        }
        // A loan must have one stable owner and currency across all installment rows.
        // Reject corrupt joins instead of attributing exposure to multiple clients.
        val loanIdentity = rows.groupBy { it.loanId }
        loanIdentity.values.forEach { loanRows ->
            val owner = loanRows.first()
            require(loanRows.all { it.clientId == owner.clientId && it.currency == owner.currency }) {
                "Un préstamo no puede pertenecer a varios clientes o monedas"
            }
        }
        val promisesList = promises.toList()
        promisesList.forEach { promise ->
            val matchingLoan = loanIdentity[promise.loanId]?.firstOrNull()
            if (matchingLoan != null) {
                require(promise.clientId == matchingLoan.clientId && promise.currency == matchingLoan.currency) {
                    "La promesa no coincide con el cliente o la moneda del préstamo"
                }
            }
        }
        val missed = PromiseFollowUpQueue.build(promisesList, asOf).groupBy { it.clientId }
        val overdue = rows.filter { it.unpaidMinor > 0 && it.dueDate.isBefore(asOf) }
        val grouped = (overdue.map { it.clientId } + missed.keys).distinct().sorted()
        return grouped.map { client ->
            val clientRows = overdue.filter { it.clientId == client }
            val clientMissed = missed[client].orEmpty()
            val oldest = clientRows.maxOfOrNull { ChronoUnit.DAYS.between(it.dueDate, asOf) } ?: 0L
            val loans = clientRows.map { it.loanId }.distinct().size
            val score = (minOf(oldest, 60L).toInt() + minOf(clientRows.size, 4) * 5 +
                minOf(loans, 2) * 10 + minOf(clientMissed.size, 2) * 15).coerceIn(0, 100)
            val level = when {
                score >= 70 -> ClientCollectionRiskLevel.CRITICAL
                score >= 45 -> ClientCollectionRiskLevel.HIGH
                score >= 20 -> ClientCollectionRiskLevel.MEDIUM
                else -> ClientCollectionRiskLevel.LOW
            }
            ClientCollectionRiskItem(
                client, level, score, clientRows.size, loans, clientMissed.size, oldest,
                clientRows.groupBy { it.currency }.mapValues { (_, values) ->
                    values.fold(0L) { total, row -> Math.addExact(total, row.unpaidMinor) }
                }.toSortedMap()
            )
        }.sortedWith(compareByDescending<ClientCollectionRiskItem> { it.riskScore }.thenBy { it.clientId })
    }
}
