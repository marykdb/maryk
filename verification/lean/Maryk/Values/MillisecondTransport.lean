import Maryk.Values.CurrentTimestampStorage

namespace Maryk.MillisecondTransport

open Maryk.CurrentTimestampStorage (joinTimestamp splitTimestamp)

def firstMillis : Int := -(2^63)
def lastMillis : Int := 2^63 - 1

/-- The observed contract of the platform conversion at millisecond precision. -/
def saturatingMillis (millis : Int) : Int :=
  max firstMillis (min lastMillis millis)

/-- Kotlin only checks the inverse at the two signed endpoints. -/
def passesTransportGuard (parts : Int × Int) : Prop :=
  let wire := saturatingMillis (joinTimestamp 1000 parts)
  wire = firstMillis ∨ wire = lastMillis → splitTimestamp 1000 wire = parts

theorem storage_and_wire_agree_exactly_on_signed_range (parts : Int × Int)
    (fraction : 0 ≤ parts.2 ∧ parts.2 < 1000) :
    passesTransportGuard parts ↔
      firstMillis ≤ joinTimestamp 1000 parts ∧ joinTimestamp 1000 parts ≤ lastMillis := by
  rcases parts with ⟨seconds, millis⟩
  simp only [passesTransportGuard, saturatingMillis, firstMillis, lastMillis,
    splitTimestamp, joinTimestamp, Prod.mk.injEq] at *
  constructor
  · intro checked
    by_cases lower : -2 ^ 63 ≤ seconds * 1000 + millis
    · by_cases upper : seconds * 1000 + millis ≤ 2 ^ 63 - 1
      · exact ⟨lower, upper⟩
      · have decoded := checked (Or.inr (by omega))
        omega
    · have decoded := checked (Or.inl (by omega))
      omega
  · intro bounds _endpoint
    omega

theorem accepted_storage_parts_survive_round_trip (parts : Int × Int)
    (fraction : 0 ≤ parts.2 ∧ parts.2 < 1000) (accepted : passesTransportGuard parts) :
    splitTimestamp 1000 (saturatingMillis (joinTimestamp 1000 parts)) = parts := by
  have bounds := (storage_and_wire_agree_exactly_on_signed_range parts fraction).1 accepted
  rcases parts with ⟨seconds, millis⟩
  simp only [saturatingMillis, firstMillis, lastMillis, splitTimestamp,
    joinTimestamp, Prod.mk.injEq] at *
  omega

/-- Both counterexamples fit the current seven-byte storage seconds representation. -/
example : ∀ millis, millis ∈ [firstMillis - 1, lastMillis + 1] →
    let stored := splitTimestamp 1000 millis;
    -(2^55 : Int) ≤ stored.1 ∧ stored.1 < (2^55 : Int) ∧
      ¬ passesTransportGuard stored := by
  intro millis member
  simp only [List.mem_cons, List.not_mem_nil, or_false] at member
  rcases member with rfl | rfl <;>
    simp [firstMillis, lastMillis, splitTimestamp, passesTransportGuard, saturatingMillis, joinTimestamp] <;> omega

end Maryk.MillisecondTransport
