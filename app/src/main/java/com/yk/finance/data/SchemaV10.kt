package com.yk.finance.data

/**
 * The v9 -> v10 migration: auto pays, and a payday that can be chosen.
 *
 * One new table and one new column, whose default is the rule every install followed before.
 * The payments themselves need no column: they are ordinary
 * ledger rows, told apart by their channel, which is stored as its own name. See [AutoPay].
 */
object SchemaV10 {

    val STATEMENTS: List<String> = listOf(
        "CREATE TABLE IF NOT EXISTS `auto_pays` (" +
            "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
            "`merchant` TEXT NOT NULL, " +
            "`bank` TEXT NOT NULL, " +
            "`accountToken` TEXT, " +
            "`limitPaise` INTEGER, " +
            "`frequency` TEXT, " +
            "`reference` TEXT, " +
            "`setUpAt` INTEGER, " +
            "`endedAt` INTEGER, " +
            "`isGuess` INTEGER NOT NULL, " +
            "`rawMessage` TEXT NOT NULL)",
        "ALTER TABLE `cycle_state` ADD COLUMN `paydayDay` INTEGER NOT NULL DEFAULT 0",
    )
}
