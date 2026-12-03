package com.infinityloan.data

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

class DatabaseMigrationTest {

    @Test
    fun migrationFourToFivePreservesInstallmentsAndCreatesAllocationLedger() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val callback = object : SupportSQLiteOpenHelper.Callback(4) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE payments (
                        operationId TEXT NOT NULL PRIMARY KEY
                    )
                """.trimIndent())
                db.execSQL("""
                    CREATE TABLE loan_installments (
                        loanId TEXT NOT NULL,
                        number INTEGER NOT NULL,
                        dueDate TEXT NOT NULL,
                        principalMinor INTEGER NOT NULL,
                        interestMinor INTEGER NOT NULL,
                        totalMinor INTEGER NOT NULL,
                        remainingPrincipalMinor INTEGER NOT NULL,
                        status TEXT NOT NULL,
                        PRIMARY KEY(loanId, number)
                    )
                """.trimIndent())
                db.execSQL("""
                    INSERT INTO loan_installments (
                        loanId, number, dueDate, principalMinor, interestMinor,
                        totalMinor, remainingPrincipalMinor, status
                    ) VALUES ('legacy-loan', 1, '2026-11-01', 9000, 1000, 10000, 0, 'PENDING')
                """.trimIndent())
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(null)
                .callback(callback)
                .build()
        )

        try {
            val db = helper.writableDatabase
            InfinityDatabase.MIGRATION_4_5.migrate(db)

            db.query("""
                SELECT principalMinor, paidLateFeeMinor, paidChargesMinor,
                       paidInterestMinor, paidPrincipalMinor
                FROM loan_installments
                WHERE loanId = 'legacy-loan' AND number = 1
            """.trimIndent()).use { cursor ->
                assertEquals(true, cursor.moveToFirst())
                assertEquals(9000L, cursor.getLong(0))
                assertEquals(0L, cursor.getLong(1))
                assertEquals(0L, cursor.getLong(2))
                assertEquals(0L, cursor.getLong(3))
                assertEquals(0L, cursor.getLong(4))
            }

            db.query("PRAGMA table_info(payment_allocations)").use { cursor ->
                val columns = mutableSetOf<String>()
                while (cursor.moveToNext()) columns.add(cursor.getString(1))
                assertEquals(
                    setOf(
                        "operationId", "loanId", "installmentNumber",
                        "lateFeePaidMinor", "chargesPaidMinor",
                        "interestPaidMinor", "principalPaidMinor"
                    ),
                    columns
                )
            }

            db.execSQL("INSERT INTO payments(operationId) VALUES ('payment-1')")
            db.execSQL("""
                INSERT INTO payment_allocations (
                    operationId, loanId, installmentNumber, lateFeePaidMinor,
                    chargesPaidMinor, interestPaidMinor, principalPaidMinor
                ) VALUES ('payment-1', 'legacy-loan', 1, 0, 0, 1000, 9000)
            """.trimIndent())
            db.query("SELECT COUNT(*) FROM payment_allocations").use { cursor ->
                assertEquals(true, cursor.moveToFirst())
                assertEquals(1L, cursor.getLong(0))
            }
        } finally {
            helper.close()
        }
    }

    @Test
    fun migrationFifteenToSixteenPreservesAllHistoricalRowsAndPaidFeeCounters() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val callback = object : SupportSQLiteOpenHelper.Callback(15) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE loans (id TEXT NOT NULL PRIMARY KEY)")
                db.execSQL("""
                    CREATE TABLE loan_installments (
                        loanId TEXT NOT NULL, number INTEGER NOT NULL, dueDate TEXT NOT NULL,
                        principalMinor INTEGER NOT NULL, interestMinor INTEGER NOT NULL,
                        totalMinor INTEGER NOT NULL, remainingPrincipalMinor INTEGER NOT NULL,
                        status TEXT NOT NULL, paidLateFeeMinor INTEGER NOT NULL DEFAULT 0,
                        paidChargesMinor INTEGER NOT NULL DEFAULT 0,
                        paidInterestMinor INTEGER NOT NULL DEFAULT 0,
                        paidPrincipalMinor INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY(loanId, number)
                    )
                """.trimIndent())
                db.execSQL("INSERT INTO loans(id) VALUES ('legacy-loan-1'), ('legacy-loan-2')")
                db.execSQL("""
                    INSERT INTO loan_installments(
                        loanId, number, dueDate, principalMinor, interestMinor, totalMinor,
                        remainingPrincipalMinor, status, paidLateFeeMinor, paidChargesMinor,
                        paidInterestMinor, paidPrincipalMinor
                    ) VALUES
                        ('legacy-loan-1', 1, '2026-11-01', 9000, 1000, 10000, 9000,
                         'PARTIAL', 125, 75, 300, 700),
                        ('legacy-loan-1', 2, '2026-12-01', 8000, 800, 8800, 8000,
                         'PENDING', 0, 0, 0, 0),
                        ('legacy-loan-2', 1, '2026-11-15', 5000, 500, 5500, 5000,
                         'PARTIAL', 40, 15, 100, 200)
                """.trimIndent())
            }
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(null).callback(callback).build()
        )
        try {
            val db = helper.writableDatabase
            MIGRATION_15_16.migrate(db)

            // The migration must neither drop legacy rows nor overwrite paid counters.
            db.query("""
                SELECT COUNT(*), SUM(paidLateFeeMinor), SUM(paidChargesMinor),
                       SUM(paidInterestMinor), SUM(paidPrincipalMinor)
                FROM loan_installments
            """.trimIndent()).use { cursor ->
                assertEquals(true, cursor.moveToFirst())
                assertEquals(3L, cursor.getLong(0))
                assertEquals(165L, cursor.getLong(1))
                assertEquals(90L, cursor.getLong(2))
                assertEquals(400L, cursor.getLong(3))
                assertEquals(900L, cursor.getLong(4))
            }

            // Contractual balances are initialized only to known historical paid
            // amounts; no unknown unpaid liability is fabricated for old loans.
            db.query("""
                SELECT loanId, number, paidLateFeeMinor, paidChargesMinor,
                       contractualLateFeeMinor, contractualChargesMinor,
                       principalMinor, remainingPrincipalMinor
                FROM loan_installments ORDER BY loanId, number
            """.trimIndent()).use { cursor ->
                assertEquals(true, cursor.moveToFirst())
                assertEquals("legacy-loan-1", cursor.getString(0))
                assertEquals(1, cursor.getInt(1))
                assertEquals(125L, cursor.getLong(2))
                assertEquals(75L, cursor.getLong(3))
                assertEquals(125L, cursor.getLong(4))
                assertEquals(75L, cursor.getLong(5))
                assertEquals(9000L, cursor.getLong(6))
                assertEquals(9000L, cursor.getLong(7))

                assertEquals(true, cursor.moveToNext())
                assertEquals(2, cursor.getInt(1))
                assertEquals(0L, cursor.getLong(4))
                assertEquals(0L, cursor.getLong(5))

                assertEquals(true, cursor.moveToNext())
                assertEquals("legacy-loan-2", cursor.getString(0))
                assertEquals(40L, cursor.getLong(4))
                assertEquals(15L, cursor.getLong(5))
                assertEquals(false, cursor.moveToNext())
            }

            db.query("""
                SELECT lateFeeEnabled, lateFeeGraceDays, lateFeeDailyRate,
                       lateFeeFixedMinor, lateFeeMaximumMinor
                FROM loans ORDER BY id
            """.trimIndent()).use { cursor ->
                assertEquals(true, cursor.moveToFirst())
                repeat(2) {
                    assertEquals(0L, cursor.getLong(0))
                    assertEquals(0L, cursor.getLong(1))
                    assertEquals("0", cursor.getString(2))
                    assertEquals(0L, cursor.getLong(3))
                    assertEquals(true, cursor.isNull(4))
                    if (it == 0) assertEquals(true, cursor.moveToNext())
                }
                assertEquals(false, cursor.moveToNext())
            }

            db.query("PRAGMA table_info(loan_installments)").use { cursor ->
                val columns = mutableSetOf<String>()
                while (cursor.moveToNext()) columns += cursor.getString(1)
                assertEquals(true, "contractualLateFeeMinor" in columns)
                assertEquals(true, "contractualChargesMinor" in columns)
            }
        } finally {
            helper.close()
        }
    }
}
