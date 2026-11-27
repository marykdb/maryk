import Std.Tactic.BVDecide

namespace Maryk.FloatingOrder

def encode {width : Nat} (signMask bits : BitVec width) : BitVec width :=
  if bits.msb then ~~~bits else bits ^^^ signMask

def decode {width : Nat} (signMask ordered : BitVec width) : BitVec width :=
  if ordered.msb then ordered ^^^ signMask else ~~~ordered

def nanBits {width : Nat} (exponent fraction bits : BitVec width) : Bool :=
  (bits &&& exponent == exponent) && (bits &&& fraction != 0)

def canonical {width : Nat} (exponent fraction quietNaN bits : BitVec width) : BitVec width :=
  if nanBits exponent fraction bits then quietNaN else bits

theorem index_naNs_share_one_encoding {width : Nat}
    (exponent fraction quietNaN a b : BitVec width)
    (nanA : nanBits exponent fraction a = true) (nanB : nanBits exponent fraction b = true) :
    canonical exponent fraction quietNaN a = canonical exponent fraction quietNaN b := by
  simp [canonical, nanA, nanB]

def magnitudeLt {width : Nat} (exponent fraction a b : BitVec width) : Bool :=
  let expA := a &&& exponent
  let expB := b &&& exponent
  BitVec.ult expA expB || (expA == expB && BitVec.ult (a &&& fraction) (b &&& fraction))

/-- Reference order derived from the IEEE sign, exponent and significand.
    Signed zeros are distinct, and every NaN ties after positive infinity. -/
def referenceLt {width : Nat} (exponent fraction a b : BitVec width) : Bool :=
  if nanBits exponent fraction a then false
  else if nanBits exponent fraction b then true
  else if a.msb != b.msb then a.msb
  else if a.msb then magnitudeLt exponent fraction b a
  else magnitudeLt exponent fraction a b

theorem raw_float_round_trip (bits : BitVec 32) :
    decode 0x80000000 (encode 0x80000000 bits) = bits := by
  simp only [decode, encode]
  bv_decide

theorem raw_double_round_trip (bits : BitVec 64) :
    decode 0x8000000000000000 (encode 0x8000000000000000 bits) = bits := by
  simp only [decode, encode]
  bv_decide

theorem float_index_order (a b : BitVec 32) :
    BitVec.ult
        (encode 0x80000000 (canonical 0x7f800000 0x007fffff 0x7fc00000 a))
        (encode 0x80000000 (canonical 0x7f800000 0x007fffff 0x7fc00000 b)) =
      referenceLt 0x7f800000 0x007fffff a b := by
  simp only [encode, canonical, referenceLt, magnitudeLt, nanBits]
  bv_decide

theorem double_index_order (a b : BitVec 64) :
    BitVec.ult
        (encode 0x8000000000000000 (canonical 0x7ff0000000000000 0x000fffffffffffff 0x7ff8000000000000 a))
        (encode 0x8000000000000000 (canonical 0x7ff0000000000000 0x000fffffffffffff 0x7ff8000000000000 b)) =
      referenceLt 0x7ff0000000000000 0x000fffffffffffff a b := by
  simp only [encode, canonical, referenceLt, magnitudeLt, nanBits]
  bv_decide

theorem reverse_float_index_order (a b : BitVec 32) :
    BitVec.ult (~~~a) (~~~b) = BitVec.ult b a := by bv_decide

theorem reverse_double_index_order (a b : BitVec 64) :
    BitVec.ult (~~~a) (~~~b) = BitVec.ult b a := by bv_decide

/-- Without canonicalization, a negative NaN sorts below negative infinity. -/
example : BitVec.ult (encode (0x80000000 : BitVec 32) 0xffc00001) (encode 0x80000000 0xff800000) = true := by decide

end Maryk.FloatingOrder
