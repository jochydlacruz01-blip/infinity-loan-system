package com.infinityloan.data

import androidx.room.withTransaction
import com.infinityloan.finance.CollectionVisitRecord
import com.infinityloan.finance.CollectionVisitAssignmentPolicy
import com.infinityloan.finance.CollectionVisitStatus
import com.infinityloan.finance.CollectionVisitWorkflow
import com.infinityloan.security.Permission
import com.infinityloan.security.StaffAuthenticationService
import com.infinityloan.security.StaffRole
import com.infinityloan.security.StaffSession
import java.time.LocalDate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/**
 * Transactional persistence boundary for field collection visits.
 * Every mutation validates the live staff session and writes its audit event atomically.
 */
class CollectionVisitService(
    private val database: InfinityDatabase,
    private val authentication: StaffAuthenticationService
) {
    fun observe(actor: StaffSession): Flow<List<CollectionVisitEntity>> {
        val visits = if (actor.profile.role == StaffRole.COLLECTOR) {
            database.collectionVisits().observeForCollector(actor.staffId)
        } else {
            database.collectionVisits().observeAll()
        }
        // Account changes are observed too, so deactivation or permission revocation
        // removes protected visit data immediately without crashing the UI.
        return combine(visits, database.staffAccounts().observeById(actor.staffId)) { rows, _ -> rows }
            .map { rows ->
                if (authentication.hasPermission(actor, Permission.COLLECTION_VISIT_VIEW)) {
                    rows
                } else {
                    emptyList()
                }
            }
    }

    suspend fun create(
        actor: StaffSession,
        loanId: String,
        plannedDate: LocalDate,
        note: String = "",
        collectorId: String = actor.staffId
    ): CollectionVisitEntity {
        require(authentication.isSessionValid(actor)) { "La sesión ha caducado." }
        require(authentication.hasPermission(actor, Permission.COLLECTION_VISIT_MANAGE)) {
            "No tienes permiso para programar visitas."
        }
        return database.withTransaction {
            // Re-check authorization inside the same database transaction as the write.
            // This narrows the window in which an account deactivation or permission
            // change could race a visit mutation after the initial UI-facing check.
            require(authentication.isSessionValid(actor)) { "La sesión ha caducado." }
            require(authentication.hasPermission(actor, Permission.COLLECTION_VISIT_MANAGE)) {
                "No tienes permiso para programar visitas."
            }
            val loan = database.loans().findById(loanId)
                ?: throw IllegalArgumentException("El préstamo no existe.")
            require(loan.status == "ACTIVE") { "El préstamo no está activo." }
            val target = if (actor.profile.role == StaffRole.COLLECTOR) null
                else database.staffAccounts().findById(collectorId)
            val assignedCollectorId = CollectionVisitAssignmentPolicy.resolve(
                actorRole = actor.profile.role,
                actorStaffId = actor.staffId,
                requestedCollectorId = collectorId,
                targetRole = target?.role,
                targetIsActive = target?.isActive == true
            )
            val record = CollectionVisitRecord(
                loanId = loan.id,
                clientId = loan.clientId,
                collectorId = assignedCollectorId,
                plannedDate = plannedDate,
                outcomeNote = note.trim()
            )
            CollectionVisitWorkflow.validate(record)
            val entity = CollectionVisitEntity(
                visitId = record.visitId,
                loanId = record.loanId,
                clientId = record.clientId,
                collectorId = record.collectorId,
                plannedDate = record.plannedDate.toString(),
                status = record.status.name,
                outcomeNote = record.outcomeNote
            )
            database.collectionVisits().insert(entity)
            database.auditLogs().insert(AuditLogEntity(
                actorStaffId = actor.staffId,
                actorUsername = actor.username,
                action = "COLLECTION_VISIT_CREATED",
                targetType = "COLLECTION_VISIT",
                targetId = entity.visitId,
                details = "loanId=${entity.loanId};plannedDate=${entity.plannedDate};collectorId=${entity.collectorId}"
            ))
            entity
        }
    }

    suspend fun changeStatus(
        actor: StaffSession,
        visitId: String,
        next: CollectionVisitStatus,
        note: String = ""
    ): Boolean {
        require(authentication.isSessionValid(actor)) { "La sesión ha caducado." }
        require(authentication.hasPermission(actor, Permission.COLLECTION_VISIT_MANAGE)) {
            "No tienes permiso para actualizar visitas."
        }
        return database.withTransaction {
            // Revalidate the persisted account and permission in the write transaction.
            require(authentication.isSessionValid(actor)) { "La sesión ha caducado." }
            require(authentication.hasPermission(actor, Permission.COLLECTION_VISIT_MANAGE)) {
                "No tienes permiso para actualizar visitas."
            }
            val existing = database.collectionVisits().findById(visitId)
                ?: throw IllegalArgumentException("La visita no existe.")
            if (actor.profile.role == StaffRole.COLLECTOR) {
                require(existing.collectorId == actor.staffId) {
                    "Solo puedes actualizar tus propias visitas."
                }
            }
            val record = CollectionVisitRecord(
                visitId = existing.visitId,
                loanId = existing.loanId,
                clientId = existing.clientId,
                collectorId = existing.collectorId,
                plannedDate = LocalDate.parse(existing.plannedDate),
                status = CollectionVisitStatus.valueOf(existing.status),
                outcomeNote = existing.outcomeNote
            )
            val changed = CollectionVisitWorkflow.transition(record, next, note)
            val rows = database.collectionVisits().transition(
                visitId = visitId,
                expectedStatus = existing.status,
                status = changed.status.name,
                note = changed.outcomeNote,
                updatedAt = System.currentTimeMillis()
            )
            if (rows != 1) return@withTransaction false
            database.auditLogs().insert(AuditLogEntity(
                actorStaffId = actor.staffId,
                actorUsername = actor.username,
                action = "COLLECTION_VISIT_STATUS_CHANGED",
                targetType = "COLLECTION_VISIT",
                targetId = visitId,
                details = "from=${existing.status};to=${changed.status.name};noteLength=${changed.outcomeNote.length}"
            ))
            true
        }
    }
    suspend fun markPaid(
        actor: StaffSession,
        visitId: String,
        paymentOperationId: String,
        note: String = ""
    ): Boolean {
        require(authentication.isSessionValid(actor)) { "La sesión ha caducado." }
        require(authentication.hasPermission(actor, Permission.COLLECTION_VISIT_MANAGE)) {
            "No tienes permiso para actualizar visitas."
        }
        require(paymentOperationId.isNotBlank()) { "Debe indicar el pago registrado." }
        return database.withTransaction {
            val existing = database.collectionVisits().findById(visitId)
                ?: throw IllegalArgumentException("La visita no existe.")
            if (actor.profile.role == StaffRole.COLLECTOR) {
                require(existing.collectorId == actor.staffId) {
                    "Solo puedes actualizar tus propias visitas."
                }
            }
            val loan = database.loans().findById(existing.loanId)
                ?: throw IllegalArgumentException("El préstamo de la visita ya no existe.")
            require(loan.clientId == existing.clientId) {
                "El cliente asociado a la visita no coincide con el préstamo."
            }
            val payment = database.payments().findByOperationId(paymentOperationId)
                ?: throw IllegalArgumentException("El pago indicado no existe.")
            require(payment.amountMinor > 0L) { "El pago no tiene un importe válido." }
            require(payment.loanId == loan.id) {
                "El pago no corresponde al préstamo de la visita."
            }
            val reversed = database.paymentReversals()
                .findByOriginalOperationId(paymentOperationId) != null
            val record = CollectionVisitRecord(
                visitId = existing.visitId,
                loanId = existing.loanId,
                clientId = existing.clientId,
                collectorId = existing.collectorId,
                plannedDate = LocalDate.parse(existing.plannedDate),
                status = CollectionVisitStatus.valueOf(existing.status),
                outcomeNote = existing.outcomeNote
            )
            val changed = CollectionVisitWorkflow.completeWithPayment(
                record = record,
                paymentMatchesLoan = payment.loanId == loan.id && loan.clientId == existing.clientId,
                paymentIsReversed = reversed,
                note = note
            )
            val rows = database.collectionVisits().transition(
                visitId = visitId,
                expectedStatus = existing.status,
                status = changed.status.name,
                note = changed.outcomeNote,
                updatedAt = System.currentTimeMillis()
            )
            if (rows != 1) return@withTransaction false
            database.auditLogs().insert(AuditLogEntity(
                actorStaffId = actor.staffId,
                actorUsername = actor.username,
                action = "COLLECTION_VISIT_MARKED_PAID",
                targetType = "COLLECTION_VISIT",
                targetId = visitId,
                details = "paymentOperationId=$paymentOperationId;loanId=${existing.loanId}"
            ))
            true
        }
    }
}
