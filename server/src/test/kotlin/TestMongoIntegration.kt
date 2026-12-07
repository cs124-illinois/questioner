package edu.illinois.cs.cs125.questioner.server

import com.google.common.truth.Truth.assertThat
import edu.illinois.cs.cs125.questioner.lib.Language
import edu.illinois.cs.cs125.questioner.lib.serialization.json
import edu.illinois.cs.cs125.questioner.lib.server.Submission
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import org.bson.BsonBoolean
import org.bson.BsonDocument
import org.bson.BsonString
import org.testcontainers.mongodb.MongoDBContainer

class TestMongoIntegration :
    StringSpec({
        val mongoContainer = MongoDBContainer("mongo:8.2.3")

        beforeSpec {
            mongoContainer.start()
        }

        afterSpec {
            mongoContainer.stop()
        }

        "should connect to MongoDB 8.2.3 and load questions by path" {
            val connectionString = "${mongoContainer.connectionString}/questioner"
            val collection = createMongoCollection(connectionString, "questions")

            // Load test questions into MongoDB
            val questions = Loader.questions.values
            questions.forEach { question ->
                val bsonDoc = BsonDocument.parse(json.encodeToString(question))
                bsonDoc.append("latest", BsonBoolean(true))
                bsonDoc.append("latestVersion", BsonBoolean(true))
                collection.insertOne(bsonDoc)
            }

            // Test getQuestionByPath with real MongoDB
            val question = getQuestionByPath("add-one", collection)
            question.shouldNotBeNull()
            question.published.path shouldBe "add-one"
        }

        "should load the latest version when several versions of a path are marked latest" {
            val connectionString = "${mongoContainer.connectionString}/questioner"
            val collection = createMongoCollection(connectionString, "questions_versions")

            // The publisher keeps one latest row per path, author and version, and marks only the
            // newest version's row latestVersion, as production held hello-world on 2026-12-07.
            val question = Loader.getByPath("add-one") ?: error("add-one question should exist")
            fun row(version: String, latestVersion: Boolean) = BsonDocument.parse(json.encodeToString(question)).apply {
                getDocument("published").put("version", BsonString(version))
                append("latest", BsonBoolean(true))
                append("latestVersion", BsonBoolean(latestVersion))
            }
            collection.insertOne(row("2020.6.0", latestVersion = false))
            collection.insertOne(row("2026.12.0", latestVersion = true))

            val loaded = getQuestionByPath("add-one", collection)
            loaded.shouldNotBeNull()
            loaded.published.version shouldBe "2026.12.0"
            loadWarmQuestion("add-one", collection).shouldNotBeNull().published.version shouldBe "2026.12.0"
        }

        "a warm question that cannot be loaded should not throw" {
            val connectionString = "${mongoContainer.connectionString}/questioner"
            val collection = createMongoCollection(connectionString, "questions_broken")

            // Two latest-version rows is bad data, but grading does not depend on it, so the warm-up
            // logs it rather than taking the server down.
            val question = Loader.getByPath("add-one") ?: error("add-one question should exist")
            repeat(2) {
                collection.insertOne(
                    BsonDocument.parse(json.encodeToString(question)).apply {
                        append("latest", BsonBoolean(true))
                        append("latestVersion", BsonBoolean(true))
                    },
                )
            }

            shouldThrow<IllegalStateException> { getQuestionByPath("add-one", collection) }
            loadWarmQuestion("add-one", collection) shouldBe null
            loadWarmQuestion("non-existent-path", collection) shouldBe null
        }

        "should return null for non-existent question path" {
            val connectionString = "${mongoContainer.connectionString}/questioner"
            val collection = createMongoCollection(connectionString, "questions_empty")

            val question = getQuestionByPath("non-existent-path", collection)
            question shouldBe null
        }

        "should load question by contentHash via Submission.getQuestion" {
            val connectionString = "${mongoContainer.connectionString}/questioner"
            val collection = createMongoCollection(connectionString, "questions_submission")

            // Load test questions into MongoDB
            val testQuestion = Loader.questions.values.first()
            val bsonDoc = BsonDocument.parse(json.encodeToString(testQuestion))
            bsonDoc.append("latest", BsonBoolean(true))
            collection.insertOne(bsonDoc)

            // Clear the cache to ensure we hit MongoDB
            questionCache.invalidateAll()

            // Create a submission with the question's contentHash
            val submission = Submission(
                type = Submission.SubmissionType.SOLVE,
                contentHash = testQuestion.published.contentHash,
                language = Language.java,
                contents = "// test",
            )

            // Test getQuestion with real MongoDB collection
            val question = submission.getQuestion(collection = collection)
            question.shouldNotBeNull()
            question.published.contentHash shouldBe testQuestion.published.contentHash
        }

        "should handle full POST flow with real MongoDB" {
            val connectionString = "${mongoContainer.connectionString}/questioner"
            val collection = createMongoCollection(connectionString, "questions_e2e")

            // Load test question into MongoDB
            val testQuestion = Loader.getByPath("add-one")
                ?: error("add-one question should exist for testing")
            val bsonDoc = BsonDocument.parse(json.encodeToString(testQuestion))
            bsonDoc.append("latest", BsonBoolean(true))
            collection.insertOne(bsonDoc)

            // Clear the cache to ensure we hit MongoDB
            questionCache.invalidateAll()

            // Get the correct solution for Java
            val correctSolution = testQuestion.getCorrect(Language.java)
                ?: error("add-one question should have Java solution")

            testApplication {
                application {
                    // Pass testingCollection but NOT testingQuestions to force MongoDB path
                    questioner(testingCollection = collection)
                }

                // Create a submission JSON
                val submissionJson = """
{
  "type": "SOLVE",
  "contentHash": "${testQuestion.published.contentHash}",
  "language": "java",
  "contents": ${json.encodeToString(correctSolution)}
}
                """.trim()

                // Test the POST route with real MongoDB
                val response = client.post("/") {
                    header("content-type", "application/json")
                    setBody(submissionJson)
                }

                // Verify the response
                assertThat(response.status).isEqualTo(HttpStatusCode.OK)

                val responseText = response.bodyAsText()
                val serverResponse = json.decodeFromString<ServerResponse>(responseText)

                assertThat(serverResponse.type).isEqualTo(Submission.SubmissionType.SOLVE)
                assertThat(serverResponse.solveResults).isNotNull()
                assertThat(serverResponse.solveResults!!.complete).isNotNull()

                // Verify that the correct solution passes
                val testingResults = serverResponse.solveResults.complete.testing!!
                assertThat(testingResults.passed).isTrue()
            }
        }

        "should return 404 for non-existent question with real MongoDB" {
            val connectionString = "${mongoContainer.connectionString}/questioner"
            val collection = createMongoCollection(connectionString, "questions_404")

            // Empty collection - no questions loaded
            questionCache.invalidateAll()

            testApplication {
                application {
                    questioner(testingCollection = collection)
                }

                val submissionJson = """
{
  "type": "SOLVE",
  "contentHash": "non-existent-hash",
  "language": "java",
  "contents": "public class Test { }"
}
                """.trim()

                val response = client.post("/") {
                    header("content-type", "application/json")
                    setBody(submissionJson)
                }

                assertThat(response.status).isEqualTo(HttpStatusCode.NotFound)
            }
        }
    })
