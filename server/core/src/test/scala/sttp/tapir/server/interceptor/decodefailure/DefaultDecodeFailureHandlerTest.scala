package sttp.tapir.server.interceptor.decodefailure

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sttp.tapir.DecodeResult.Error.{JsonDecodeException, JsonError, MultipartDecodeException}
import sttp.tapir.generic.auto._
import sttp.tapir.server.TestUtil.createTestRequest
import sttp.tapir.server.interceptor.DecodeFailureContext
import sttp.tapir.{DecodeResult, FieldName, Schema, ValidationError, ValidationResult, Validator, endpoint, query}

class DefaultDecodeFailureHandlerTest extends AnyFlatSpec with Matchers {
  it should "create a validation error message for a nested field" in {
    // given
    implicit val addressNumberSchema: Schema[Int] = Schema.schemaForInt.validate(Validator.min(1))

    // when
    val validationErrors = implicitly[Schema[Person]].applyValidation(Person("John", Address("Lane", 0)))

    // then
    DefaultDecodeFailureHandler.ValidationMessages.validationErrorsMessage(
      validationErrors
    ) shouldBe "expected address.number to be greater than or equal to 1, but got 0"
  }

  it should "create a validation error message including encoded enumeration values" in {
    // given
    val numberSchema: Schema[Int] = Schema.schemaForInt.validate(Validator.enumeration(List(1, 2, 3)).encode(_.toBinaryString))

    // when
    val validationErrors = numberSchema.applyValidation(4)

    // then
    DefaultDecodeFailureHandler.ValidationMessages.validationErrorsMessage(
      validationErrors
    ) shouldBe "expected value to be one of (1, 10, 11), but got: 4"
  }

  it should "create an error message including failed json paths" in {
    // given
    val error = JsonDecodeException(
      List(
        JsonError("error.path.missing", List(FieldName("obj"), FieldName("customer"), FieldName("yearOfBirth"))),
        JsonError("error.path.missing", List(FieldName("obj"), FieldName("items[0]"), FieldName("price")))
      ),
      new Exception("JsResultException")
    )

    // when
    val msg = DefaultDecodeFailureHandler.FailureMessages.failureDetailMessage(DecodeResult.Error("", error))

    // then
    msg shouldBe Some("error.path.missing at 'obj.customer.yearOfBirth', error.path.missing at 'obj.items[0].price'")
  }

  it should "create an error message including failed multipart parts" in {
    // given
    val error = MultipartDecodeException(List(("part1", DecodeResult.Missing)))

    // when
    val msg = DefaultDecodeFailureHandler.FailureMessages.failureDetailMessage(DecodeResult.Error("", error))

    // then
    msg shouldBe Some("part: part1 (missing)")
  }

  it should "enclose string values in error messages in quotes" in {
    DefaultDecodeFailureHandler.ValidationMessages.validationErrorsMessage(
      List(ValidationError(Validator.maxLength(1), "abc"))
    ) shouldBe "expected value to have length less than or equal to 1, but got: \"abc\""

    DefaultDecodeFailureHandler.ValidationMessages.validationErrorsMessage(
      List(ValidationError(Validator.max(10), 11))
    ) shouldBe "expected value to be less than or equal to 10, but got 11"
  }

  // (validation error, message without the received value, default message)
  private val messagesForEveryValidator: List[(ValidationError[?], String, String)] = List(
    (
      ValidationError(Validator.min(1), 0),
      "expected value to be greater than or equal to 1",
      "expected value to be greater than or equal to 1, but got 0"
    ),
    (
      ValidationError(Validator.max(1, exclusive = true), 1),
      "expected value to be less than 1",
      "expected value to be less than 1, but got 1"
    ),
    (
      ValidationError(Validator.pattern[String]("^[a-z]+$"), "<b>"),
      "expected value to match: ^[a-z]+$",
      "expected value to match: ^[a-z]+$, but got: \"<b>\""
    ),
    (
      ValidationError(Validator.minLength[String](2), "a"),
      "expected value to have length greater than or equal to 2",
      "expected value to have length greater than or equal to 2, but got: \"a\""
    ),
    (
      ValidationError(Validator.maxLength[String](1), "ab"),
      "expected value to have length less than or equal to 1",
      "expected value to have length less than or equal to 1, but got: \"ab\""
    ),
    (
      ValidationError(Validator.minSize[Int, List](2), List(1)),
      "expected size of value to be greater than or equal to 2",
      "expected size of value to be greater than or equal to 2, but got 1"
    ),
    (
      ValidationError(Validator.maxSize[Int, List](1), List(1, 2)),
      "expected size of value to be less than or equal to 1",
      "expected size of value to be less than or equal to 1, but got 2"
    ),
    (
      ValidationError(Validator.Custom[String](_ => ValidationResult.Invalid()), "<b>"),
      "expected value to pass validation",
      "expected value to pass validation, but got: \"<b>\""
    ),
    (
      ValidationError(Validator.enumeration(List(1, 2, 3)), 4),
      "expected value to be one of (1, 2, 3)",
      "expected value to be one of (1, 2, 3), but got: 4"
    ),
    (
      ValidationError(Validator.min(1), 0, Nil, Some("must be positive")),
      "expected value to pass validation: must be positive",
      "expected value to pass validation: must be positive, but got: 0"
    )
  )

  it should "leave the received value out of the message for every validator when asked to" in {
    messagesForEveryValidator.foreach { case (error, withoutValue, _) =>
      DefaultDecodeFailureHandler.ValidationMessages.validationErrorMessage(error, includeInvalidValue = false) shouldBe withoutValue
    }
  }

  it should "keep the received value in the message for every validator by default" in {
    messagesForEveryValidator.foreach { case (error, _, withValue) =>
      DefaultDecodeFailureHandler.ValidationMessages.validationErrorMessage(error) shouldBe withValue
      DefaultDecodeFailureHandler.ValidationMessages.validationErrorMessage(error, includeInvalidValue = true) shouldBe withValue
    }
  }

  it should "leave the received value out of the message for a nested field when asked to" in {
    // given
    implicit val addressNumberSchema: Schema[Int] = Schema.schemaForInt.validate(Validator.min(1))

    // when
    val validationErrors = implicitly[Schema[Person]].applyValidation(Person("John", Address("Lane", 0)))

    // then
    DefaultDecodeFailureHandler.ValidationMessages.validationErrorsMessage(
      validationErrors,
      includeInvalidValue = false
    ) shouldBe "expected address.number to be greater than or equal to 1"
  }

  it should "leave the invalid value out of failure details and failure messages when asked to" in {
    // given
    val invalidValue = DecodeResult.InvalidValue(List(ValidationError(Validator.min(1), 0)))
    val multipart = DecodeResult.Error("", MultipartDecodeException(List(("part1", invalidValue))))
    val input = query[Int]("amount")
    val ctx = DecodeFailureContext(endpoint.in(input), input, invalidValue, createTestRequest(Nil))

    // when
    val detail = DefaultDecodeFailureHandler.FailureMessages.failureDetailMessage(invalidValue, includeInvalidValue = false)
    val partDetail = DefaultDecodeFailureHandler.FailureMessages.failureDetailMessage(multipart, includeInvalidValue = false)
    val msg = DefaultDecodeFailureHandler.FailureMessages.failureMessage(ctx, includeInvalidValue = false)

    // then
    detail shouldBe Some("expected value to be greater than or equal to 1")
    partDetail shouldBe Some("part: part1 (expected value to be greater than or equal to 1)")
    msg shouldBe "Invalid value for: query parameter amount (expected value to be greater than or equal to 1)"
  }

  case class Person(name: String, address: Address)
  case class Address(street: String, number: Int)
}
