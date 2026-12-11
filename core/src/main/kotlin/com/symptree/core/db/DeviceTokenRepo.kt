package com.symptree.core.db

import com.symptree.core.push.DeviceToken
import com.symptree.core.push.PushProvider

/**
 * Raw-JDBC access to `device_tokens` (FR-TT7WZ2, issue #21): the FCM and APNs
 * registration tokens the patient app registers for one patient account.
 *
 * Every function takes the clinic first (technical-spec.md § 4.4) and matches
 * it, so a token is only ever read or removed within its account's clinic.
 */
class DeviceTokenRepo(private val database: PostgresDatabase) {

    /**
     * Register [device] for [accountId]. Registering the same token again keeps
     * one row and takes the newest app id.
     */
    fun register(clinicId: Long, accountId: Long, device: DeviceToken) {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "INSERT INTO device_tokens (clinic_id, account_id, provider, app_id, token) " +
                    "VALUES (?, ?, ?, ?, ?) " +
                    "ON CONFLICT (account_id, provider, token) DO UPDATE SET app_id = EXCLUDED.app_id",
            ).use { ps ->
                ps.setLong(1, clinicId)
                ps.setLong(2, accountId)
                ps.setString(3, device.provider.wire)
                ps.setString(4, device.appId)
                ps.setString(5, device.token)
                ps.executeUpdate()
            }
        }
    }

    /** Remove [token] of [provider] from [accountId]. Returns the rows removed: 0 when it was not registered. */
    fun remove(clinicId: Long, accountId: Long, provider: PushProvider, token: String): Int {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "DELETE FROM device_tokens WHERE clinic_id = ? AND account_id = ? AND provider = ? AND token = ?",
            ).use { ps ->
                ps.setLong(1, clinicId)
                ps.setLong(2, accountId)
                ps.setString(3, provider.wire)
                ps.setString(4, token)
                return ps.executeUpdate()
            }
        }
    }

    /** Every device registered for [accountId] in [clinicId], oldest first. */
    fun listForAccount(clinicId: Long, accountId: Long): List<DeviceToken> {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT provider, app_id, token FROM device_tokens " +
                    "WHERE clinic_id = ? AND account_id = ? ORDER BY id",
            ).use { ps ->
                ps.setLong(1, clinicId)
                ps.setLong(2, accountId)
                ps.executeQuery().use { rs ->
                    val out = mutableListOf<DeviceToken>()
                    while (rs.next()) {
                        val provider = PushProvider.fromWire(rs.getString("provider")) ?: continue
                        out += DeviceToken(provider, rs.getString("app_id"), rs.getString("token"))
                    }
                    return out
                }
            }
        }
    }
}
