/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.adk.kt.sessions.room

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.room.withTransaction
import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.annotations.SecretAccess
import com.google.adk.kt.events.Event
import com.google.adk.kt.ids.Uuid
import com.google.adk.kt.logging.LoggerFactory
import com.google.adk.kt.sessions.GetSessionConfig
import com.google.adk.kt.sessions.ListEventsResponse
import com.google.adk.kt.sessions.ListSessionsResponse
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionException
import com.google.adk.kt.sessions.SessionJson
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.sessions.SessionService
import com.google.adk.kt.sessions.State
import com.google.adk.kt.sessions.splitInitialStateByScope
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * A persistent [SessionService] backed by a Room/SQLite database in the consumer app's private
 * storage.
 *
 * Sessions, events, and app/user state survive process death and device reboot. Use this in place
 * of [InMemorySessionService][com.google.adk.kt.sessions.InMemorySessionService] when constructing
 * a [Runner][com.google.adk.kt.runners.Runner] in an Android consumer app.
 *
 * Default usage — one instance per `Application`:
 * ```kotlin
 * val sessionService = RoomSessionService.fromContext(applicationContext)
 * ```
 *
 * Pass a distinct `databaseName` to give an agent its own SQLite file (e.g. when two agents in the
 * same app should not see each other's sessions even within the same `appName`):
 * ```kotlin
 * val agentASessions = RoomSessionService.fromContext(context, "agent_a.db")
 * val agentBSessions = RoomSessionService.fromContext(context, "agent_b.db")
 * ```
 *
 * Dispatching is handled by Room — `suspend fun` DAO calls run on Room's internal transaction
 * executor, so this class does not need to wrap calls in `withContext`.
 */
class RoomSessionService internal constructor(private val database: AdkSessionsDatabase) :
  SessionService, AutoCloseable {

  private val dao: SessionsDao = database.sessionsDao()
  private val logger = LoggerFactory.getLogger(RoomSessionService::class)

  override suspend fun createSession(key: SessionKey, state: Map<String, Any>?): Session {
    require(key.id == null || key.id.isNotBlank()) { "SessionKey.id must not be blank" }
    val resolvedId = key.id ?: Uuid.random()
    val now = Clock.System.now().toEpochMilliseconds()

    // Route the initial state by prefix via the shared splitInitialStateByScope, as
    // InMemorySessionService.createSession does. Create pre-filters the REMOVED sentinel (append
    // honors it); see the helper for how each scope is routed.
    val scoped = splitInitialStateByScope(state.orEmpty().filterValues { it !== State.REMOVED })

    // The insert, the scoped seeds and the read-back all share one transaction, so a partial
    // failure cannot leave a session row without its state seeds, and a concurrent appendEvent
    // cannot tear the session this returns.
    return try {
      database.withTransaction {
        dao.insertSession(
          StorageSession(
            appName = key.appName,
            userId = key.userId,
            id = resolvedId,
            state = scoped.sessionState,
            createTime = now,
            updateTime = now,
          )
        )
        dao.insertAppStateIfAbsent(
          StorageAppState(appName = key.appName, state = emptyMap(), updateTime = now)
        )
        dao.insertUserStateIfAbsent(
          StorageUserState(
            appName = key.appName,
            userId = key.userId,
            state = emptyMap(),
            updateTime = now,
          )
        )
        // Merged after the if-absent inserts, so a seed lands on whatever the scope already holds
        // rather than replacing it.
        dao.mergeScopedState(key.appName, key.userId, scoped.appState, scoped.userState, now)
        buildSession(
          key = SessionKey(key.appName, key.userId, resolvedId),
          sessionState = scoped.sessionState,
          events = mutableListOf(),
          lastUpdateMs = now,
        )
      }
    } catch (e: SQLiteConstraintException) {
      // The session row is the only abort-on-conflict insert here, so the id is already taken.
      throw SessionException(SessionException.SESSION_ALREADY_EXISTS, e)
    }
  }

  @OptIn(ExperimentalAuthApi::class)
  override suspend fun getSession(key: SessionKey, config: GetSessionConfig?): Session? {
    val id = requireNotNull(key.id) { "SessionKey.id must not be null for getSession" }
    // Wrap reads in a transaction so the returned Session is a consistent snapshot across
    // session row, events, and app/user state — concurrent appendEvent calls can't tear it.
    return database.withTransaction {
      val row = dao.getSession(key.appName, key.userId, id) ?: return@withTransaction null

      val numRecent = config?.numRecentEvents
      val sinceTimestampMs = config?.afterTimestamp?.toEpochMilliseconds()
      if (numRecent != null && sinceTimestampMs != null) {
        logger.debug {
          "GetSessionConfig sets both numRecentEvents and afterTimestamp; combining them and " +
            "returning the most recent $numRecent event(s) at or after afterTimestamp."
        }
      }
      val eventRows: List<StorageEvent> =
        when {
          numRecent == 0 -> emptyList()
          numRecent != null -> {
            val recent = dao.listRecentEvents(key.appName, key.userId, id, numRecent)
            if (sinceTimestampMs != null) recent.filter { it.timestamp >= sinceTimestampMs }
            else recent
          }
          sinceTimestampMs != null ->
            dao.listEventsAfter(key.appName, key.userId, id, sinceTimestampMs)
          else -> dao.listEvents(key.appName, key.userId, id)
        }

      buildSession(
        key = SessionKey(row.appName, row.userId, row.id),
        sessionState = row.state,
        events = eventRows.map { SessionJson.decodeEvent(it.eventData) }.toMutableList(),
        lastUpdateMs = row.updateTime,
      )
    }
  }

  override suspend fun listSessions(appName: String, userId: String): ListSessionsResponse {
    // Wrap reads in a transaction so the returned list is a consistent snapshot across
    // sessions and app/user state — concurrent appendEvent calls can't tear it.
    val sessions = database.withTransaction {
      val rows = dao.listSessions(appName, userId)
      // Fetch the per-(appName, userId) global state rows once for the whole list, not
      // per-session.
      val appState = dao.getAppState(appName)
      val userState = dao.getUserState(appName, userId)
      rows.map { row ->
        buildSession(
          key = SessionKey(row.appName, row.userId, row.id),
          sessionState = row.state,
          events = mutableListOf(),
          lastUpdateMs = row.updateTime,
          prefetchedAppState = appState,
          prefetchedUserState = userState,
        )
      }
    }
    return ListSessionsResponse(sessions = sessions)
  }

  override suspend fun deleteSession(key: SessionKey) {
    val id = requireNotNull(key.id) { "SessionKey.id must not be null for deleteSession" }
    dao.deleteSession(StorageSessionKey(key.appName, key.userId, id))
    // Events cascade via FK ON DELETE CASCADE.
  }

  @OptIn(ExperimentalAuthApi::class)
  override suspend fun listEvents(key: SessionKey): ListEventsResponse {
    val id = requireNotNull(key.id) { "SessionKey.id must not be null for listEvents" }
    val rows = dao.listEvents(key.appName, key.userId, id)
    val events = rows.map { SessionJson.decodeEvent(it.eventData) }
    return ListEventsResponse(events = events)
  }

  /**
   * Closes the underlying Room database, releasing the file handle. Primarily useful for tests that
   * construct and destroy services repeatedly. In a normal app the database stays open for the
   * process lifetime — Android does not require explicit close.
   */
  override fun close() {
    database.close()
  }

  @OptIn(ExperimentalAuthApi::class, SecretAccess::class)
  override suspend fun appendEvent(session: Session, event: Event): Event {
    // Partial (streaming) events are superseded by the final aggregated event, so skip them.
    if (event.partial) return event
    val id = requireNotNull(session.key.id) { "Session.key.id must not be null for appendEvent" }
    val appName = session.key.appName
    val userId = session.key.userId

    // Apply+remove `temp:` before persisting; the stale check below reads the old lastUpdateTime.
    session.state.applyTempDelta(event.actions.stateDelta)
    event.actions.removeTempKeys()

    // Split the (now `temp:`-free) persistable delta into three buckets (app / user / session).
    val appDelta = mutableMapOf<String, Any>()
    val userDelta = mutableMapOf<String, Any>()
    val sessionDelta = mutableMapOf<String, Any>()
    for ((k, v) in event.actions.stateDelta) {
      when {
        k.startsWith(State.APP_PREFIX) -> appDelta[k.substring(State.APP_PREFIX.length)] = v
        k.startsWith(State.USER_PREFIX) -> userDelta[k.substring(State.USER_PREFIX.length)] = v
        else -> sessionDelta[k] = v
      }
    }

    // The read-merge-write for each non-empty bucket happens inside the @Transaction so concurrent
    // appends across sessions of the same appName/userId cannot lose updates.
    dao.appendEventAtomic(
      appName = appName,
      userId = userId,
      sessionId = id,
      expectedUpdateTime = session.lastUpdateTime.toEpochMilliseconds(),
      appDelta = appDelta,
      userDelta = userDelta,
      sessionDelta = sessionDelta,
      eventRow =
        StorageEvent(
          id = event.id,
          appName = appName,
          userId = userId,
          sessionId = id,
          invocationId = event.invocationId,
          timestamp = event.timestamp,
          eventData = SessionJson.encodeEvent(event),
        ),
    )

    // super applies the remaining (non-`temp:`) delta, appends the event, sets lastUpdateTime.
    val unused = super.appendEvent(session, event)
    return event
  }

  /**
   * Builds a [Session] with the session-scoped state merged with current app/user state.
   *
   * If [prefetchedAppState] / [prefetchedUserState] are supplied (e.g. by [listSessions], which
   * fetches them once per `(appName, userId)` instead of per session row), they are used directly
   * to avoid N+1 DAO queries. Otherwise the rows are fetched lazily.
   */
  private suspend fun buildSession(
    key: SessionKey,
    sessionState: Map<String, Any>,
    events: MutableList<Event>,
    lastUpdateMs: Long,
    prefetchedAppState: StorageAppState? = null,
    prefetchedUserState: StorageUserState? = null,
  ): Session {
    val appRow = prefetchedAppState ?: dao.getAppState(key.appName)
    val userRow = prefetchedUserState ?: dao.getUserState(key.appName, key.userId)
    // Build the full state map first, then construct State once. Using State.set (`merged[k] = v`)
    // would record every app:/user: key in the delta, so a freshly loaded session would wrongly
    // report the whole app/user state as modified this invocation.
    val mergedState = sessionState.toMutableMap()
    appRow?.state?.forEach { (k, v) -> mergedState["${State.APP_PREFIX}$k"] = v }
    userRow?.state?.forEach { (k, v) -> mergedState["${State.USER_PREFIX}$k"] = v }
    return Session(
      key = key,
      state = State(initialState = mergedState),
      events = events,
      lastUpdateTime = Instant.fromEpochMilliseconds(lastUpdateMs),
    )
  }

  companion object {
    /** Default DB filename under `<context.applicationContext>/databases/`. */
    const val DEFAULT_DATABASE_NAME: String = "adk_sessions.db"

    /**
     * Builds a [RoomSessionService] backed by a Room database under
     * `<applicationContext.getDatabasePath(databaseName)>`.
     *
     * Uses [Context.getApplicationContext] internally to avoid Activity leaks.
     */
    fun fromContext(
      context: Context,
      databaseName: String = DEFAULT_DATABASE_NAME,
    ): RoomSessionService {
      val database =
        Room.databaseBuilder(
            context.applicationContext,
            AdkSessionsDatabase::class.java,
            databaseName,
          )
          .build()
      return RoomSessionService(database)
    }
  }
}
