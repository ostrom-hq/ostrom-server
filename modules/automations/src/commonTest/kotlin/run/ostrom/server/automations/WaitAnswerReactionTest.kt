// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.automations

import run.ostrom.server.automations.domain.AnswerWaitUseCaseImpl
import run.ostrom.server.automations.domain.InvalidWaitException
import run.ostrom.server.automations.domain.NoWaitAnswerReaction
import run.ostrom.server.automations.domain.StartRequestWait
import run.ostrom.server.automations.domain.StartRequestWaitsImpl
import run.ostrom.server.automations.domain.Wait
import run.ostrom.server.automations.domain.WaitAction
import run.ostrom.server.automations.domain.WaitAnswer
import run.ostrom.server.automations.domain.WaitAnswerReaction
import run.ostrom.server.automations.domain.WaitField
import run.ostrom.server.automations.domain.WaitFieldType
import run.ostrom.server.automations.domain.WaitKeyConflictException
import run.ostrom.server.automations.domain.WaitLimitException
import run.ostrom.server.automations.domain.WaitMessages
import run.ostrom.server.automations.domain.WaitSpec
import run.ostrom.server.automations.domain.WaitStatus
import run.ostrom.server.automations.fakes.ALICE
import run.ostrom.server.automations.fakes.InMemoryWaits
import run.ostrom.server.automations.fakes.ORG_A
import run.ostrom.server.automations.fakes.RecordingEvents
import run.ostrom.server.automations.fakes.TestClock
import run.ostrom.server.automations.fakes.alice
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** What the server does with the answers of the waits it made (TeamCode's `WaitAnswerReaction`). */
class WaitAnswerReactionTest {
    private val repository = InMemoryWaits()
    private val events = RecordingEvents()
    private val clock = TestClock()

    /** Reacts to the waits titled `Start`, with [line]; counts its runs. */
    private inner class Starting(var line: String? = "started session \"x\"") : WaitAnswerReaction {
        var runs = 0
        var before: suspend (Wait) -> Unit = {}

        override fun reacts(wait: Wait): Boolean = wait.question.title == "Start"

        override suspend fun answered(wait: Wait): String? {
            runs++
            before(wait)
            return line
        }
    }

    private fun wait(title: String = "Start", session: String? = "s-1"): Wait = Wait(
        id = Uuid.random(),
        orgId = ORG_A,
        kind = "human_request",
        status = WaitStatus.OPEN,
        sessionId = session,
        runId = null,
        assignee = ALICE.toString(),
        createdBy = ALICE.toString(),
        question = WaitSpec(title, actions = listOf(WaitAction("approve", "Approve"))),
        answer = null,
        createdAt = clock.now,
        resolvedAt = null,
        idempotencyKey = null,
    ).also { repository.waits[it.id] = it }

    @Test
    fun anAnswerTheServerReactsToWakesItsSessionOnceWithWhatWasDone() = runTest {
        val reaction = Starting()
        val answers = AnswerWaitUseCaseImpl(repository, events, clock, reaction = reaction)
        val asked = wait()

        val answered = answers.answer(alice, asked.id, "approve", emptyMap())

        assertEquals("started session \"x\"", answered.outcome)
        assertEquals(listOf("resolved" to asked.id), events.seen, "Woken once, after the reaction")
        assertTrue(asked.id in repository.wakePending, "Handed to the agent with its line")
        val message = WaitMessages.answered(answered, "alice")
        assertTrue(message.endsWith("\nresult: started session \"x\""), message)

        // The same answer again: the line is kept, nothing runs twice.
        assertEquals(answered, answers.answer(alice, asked.id, "approve", emptyMap()))
        assertEquals(1, reaction.runs)
        assertEquals(1, events.seen.size)
    }

    @Test
    fun aRefusalTheServerDoesNothingForWakesWithoutALine() = runTest {
        val answers = AnswerWaitUseCaseImpl(repository, events, clock, reaction = Starting(line = null))
        val asked = wait()

        val answered = answers.answer(alice, asked.id, "approve", emptyMap())

        assertEquals("", answered.outcome)
        assertFalse("result:" in WaitMessages.answered(answered, "alice"))
    }

    @Test
    fun anAnswerStoredBeforeTheServerStoppedReactsWhenItIsSentAgain() = runTest {
        val reaction = Starting()
        val answers = AnswerWaitUseCaseImpl(repository, events, clock, reaction = reaction)
        val asked = wait()
        val answer = WaitAnswer("approve", emptyMap(), ALICE.toString(), clock.now)
        repository.resolve(ORG_A, asked.id, answer, wake = false)
        assertFalse(asked.id in repository.wakePending, "Not handed over before the reaction ran")

        val again = answers.answer(alice, asked.id, "approve", emptyMap())

        assertEquals("started session \"x\"", again.outcome)
        assertEquals(listOf("resolved" to asked.id), events.seen)
    }

    @Test
    fun aConcurrentRetryThatKeptTheLineFirstWins() = runTest {
        val reaction = Starting()
        reaction.before = { repository.react(it.orgId, it.id, "the other retry's") }
        val answers = AnswerWaitUseCaseImpl(repository, events, clock, reaction = reaction)
        val asked = wait()

        val answered = answers.answer(alice, asked.id, "approve", emptyMap())

        assertNull(answered.outcome, "The wait as this request answered it")
        assertEquals("the other retry's", repository.waits.getValue(asked.id).outcome)
        assertEquals(emptyList(), events.seen, "The retry that kept the line woke the session")
    }

    @Test
    fun anAnswerTheServerDoesNotReactToWakesAtOnce() = runTest {
        val reaction = Starting()
        val answers = AnswerWaitUseCaseImpl(repository, events, clock, reaction = reaction)
        val asked = wait(title = "Review")

        val answered = answers.answer(alice, asked.id, "approve", emptyMap())

        assertNull(answered.outcome)
        assertEquals(0, reaction.runs)
        assertEquals(listOf("resolved" to asked.id), events.seen)
        assertEquals(answered, answers.answer(alice, asked.id, "approve", emptyMap()), "A replay")
        assertEquals(0, reaction.runs)
    }

    @Test
    fun withoutAReactionNothingReacts() = runTest {
        val asked = wait()
        assertFalse(NoWaitAnswerReaction.reacts(asked))
        assertNull(NoWaitAnswerReaction.answered(asked))
    }

    @Test
    fun theLineIsKeptWholeOnOneLineUnderTheCap() {
        val long = wait().copy(
            question = WaitSpec(
                "Start",
                fields = listOf(WaitField("message", WaitFieldType.TEXT, "Message", maxLength = 32_000)),
            ),
            answer = WaitAnswer("approve", mapOf("message" to JsonPrimitive("a".repeat(32_000))), "alice", clock.now),
            outcome = "first\nsecond\u0007 " + "b".repeat(3_000),
        )

        val message = WaitMessages.answered(long, "alice")

        assertEquals(WaitMessages.MAX_LENGTH, message.length)
        val result = message.substringAfter("\nresult: ")
        assertTrue(result.startsWith("first second "), result.take(20))
        assertEquals(2_000, result.length)
        assertTrue(message.substringBefore("\nresult: ").endsWith("\n…"), "The answer is cut before the line")
    }

    @Test
    fun aStartRequestOpensOneWaitOfItsSessionPerKey() = runTest {
        val waits = StartRequestWaitsImpl(repository, events, clock)
        val question = WaitSpec(" Start ", actions = listOf(WaitAction("approve", "Approve")))
        val request = StartRequestWait(ORG_A, ALICE.toString(), "s-1", question, "k-1")

        val first = waits.open(request)
        assertFalse(first.replayed)
        assertEquals("Start", first.wait.question.title, "Checked as any question")
        assertEquals("session-start:k-1", first.wait.idempotencyKey)
        assertEquals(listOf("created" to first.wait.id), events.seen)

        repository.duplicateNext = first.wait
        val again = waits.open(request)
        assertTrue(again.replayed)
        assertEquals(first.wait.id, again.wait.id)

        repository.duplicateNext = first.wait.copy(id = Uuid.random(), idempotencyKey = "elsewhere")
        assertFailsWith<WaitKeyConflictException> { waits.open(request.copy(key = "k-2")) }
        assertFailsWith<InvalidWaitException> { waits.open(request.copy(question = WaitSpec(" "))) }
        repeat(20) {
            val id = Uuid.random()
            repository.waits[id] = first.wait.copy(id = id)
        }
        assertFailsWith<WaitLimitException> { waits.open(request.copy(key = "k-3")) }
    }
}
