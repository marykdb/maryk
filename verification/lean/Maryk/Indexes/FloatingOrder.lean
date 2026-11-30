import Std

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

private theorem raw_round_trip {width : Nat} (positive : 0 < width)
    (signMask bits : BitVec width) (sign : signMask.msb = true) :
    decode signMask (encode signMask bits) = bits := by
  cases bitsSign : bits.msb <;> simp [decode, encode, bitsSign, positive, sign, BitVec.xor_assoc]

theorem raw_float_round_trip (bits : BitVec 32) :
    decode 0x80000000 (encode 0x80000000 bits) = bits := by
  exact raw_round_trip (by decide) _ _ (by decide)

theorem raw_double_round_trip (bits : BitVec 64) :
    decode 0x8000000000000000 (encode 0x8000000000000000 bits) = bits := by
  exact raw_round_trip (by decide) _ _ (by decide)

/-- The exponent mask selects a whole quotient above the low fraction bits. -/
private theorem exponent_component (bits exponentWidth fractionWidth : Nat) :
    bits &&& ((2 ^ exponentWidth - 1) * 2 ^ fractionWidth) =
      2 ^ fractionWidth * ((bits / 2 ^ fractionWidth) % 2 ^ exponentWidth) := by
  conv => lhs
          rw [← Nat.div_add_mod (bits &&& ((2 ^ exponentWidth - 1) * 2 ^ fractionWidth)) (2 ^ fractionWidth)]
  rw [Nat.and_div_two_pow, Nat.and_mod_two_pow, Nat.mul_mod_left,
    Nat.mul_div_cancel _ (Nat.two_pow_pos fractionWidth), Nat.and_two_pow_sub_one_eq_mod]
  simp

private theorem xor_sign_bit (bits signIndex : Nat) (lower : bits < 2 ^ signIndex) :
    bits ^^^ 2 ^ signIndex = 2 ^ signIndex + bits := by
  have disjoint := Nat.two_pow_add_eq_or_of_lt lower 1
  simp only [Nat.mul_one] at disjoint
  rw [disjoint]
  apply Nat.eq_of_testBit_eq
  intro index
  by_cases same : signIndex = index
  · subst index
    simp [Nat.testBit_lt_two_pow lower]
  · simp [same]

private theorem encode_nat {width : Nat} (signMask bits : BitVec width)
    (mask : signMask.toNat = 2 ^ (width - 1)) :
    (encode signMask bits).toNat =
      if bits.msb then 2 ^ width - 1 - bits.toNat else 2 ^ (width - 1) + bits.toNat := by
  cases sign : bits.msb
  · simp [encode, sign, mask, xor_sign_bit bits.toNat (width - 1) (BitVec.toNat_lt_of_msb_false sign)]
  · simp [encode, sign]

-- The two IEEE layouts differ only in the widths of their bit fields.
local macro "prove_index_order" width:num ebits:num fbits:num s:num e:num f:num q:num
    a:ident b:ident : tactic =>
  `(tactic| (
    have exponentPart (x : BitVec $width) :
        (x &&& $e).toNat = 2 ^ $fbits * ((x.toNat / 2 ^ $fbits) % 2 ^ $ebits) := by
      rw [BitVec.toNat_and]
      exact exponent_component x.toNat $ebits $fbits
    have fractionPart (x : BitVec $width) : (x &&& $f).toNat = x.toNat % 2 ^ $fbits := by
      rw [BitVec.toNat_and]
      exact Nat.and_two_pow_sub_one_eq_mod x.toNat $fbits
    have encoded (x : BitVec $width) :
        (encode $s x).toNat =
          if x.msb then 2 ^ $width - 1 - x.toNat else 2 ^ ($width - 1) + x.toNat :=
      encode_nat $s x (by decide)
    have nan (x : BitVec $width) :
        nanBits $e $f x = true ↔
          (x.toNat / 2 ^ $fbits) % 2 ^ $ebits = 2 ^ $ebits - 1 ∧ x.toNat % 2 ^ $fbits ≠ 0 := by
      simp only [nanBits, Bool.and_eq_true, beq_iff_eq, bne_iff_ne, ne_eq, ← BitVec.toNat_inj,
        exponentPart, fractionPart, BitVec.toNat_zero]
      change (2 ^ $fbits * ((x.toNat / 2 ^ $fbits) % 2 ^ $ebits) =
        (2 ^ $ebits - 1) * 2 ^ $fbits ∧ x.toNat % 2 ^ $fbits ≠ 0) ↔ _
      omega
    have magnitude (x y : BitVec $width) :
        magnitudeLt $e $f x y = true ↔ x.toNat % 2 ^ ($width - 1) < y.toNat % 2 ^ ($width - 1) := by
      have highLow (z : BitVec $width) := @Nat.mod_mul (2 ^ $fbits) (2 ^ $ebits) z.toNat
      simp only [magnitudeLt, Bool.or_eq_true, Bool.and_eq_true, beq_iff_eq, ← BitVec.toNat_inj,
        BitVec.ult_eq_decide, decide_eq_true_eq, exponentPart, fractionPart]
      change _ ↔ x.toNat % (2 ^ $fbits * 2 ^ $ebits) < y.toNat % (2 ^ $fbits * 2 ^ $ebits)
      rw [highLow x, highLow y]
      omega
    have boundA := ($a).isLt
    have boundB := ($b).isLt
    have quietRank : (encode $s ($q : BitVec $width)).toNat = 2 ^ ($width - 1) + $q := by decide
    rw [Bool.eq_iff_iff]
    by_cases na : nanBits $e $f $a = true <;> by_cases nb : nanBits $e $f $b = true <;>
      cases sa : ($a).msb <;> cases sb : ($b).msb
    all_goals
      simp only [canonical, referenceLt, na, nb, ite_true, ite_false, sa, sb, BitVec.ult_eq_decide]
      repeat (first | rw [quietRank] | rw [encoded])
      simp [sa, sb]
    all_goals
      try erw [magnitude]
      simp only [BitVec.msb_eq_decide, decide_eq_true_eq, decide_eq_false_iff_not] at sa sb
      simp only [nan] at na nb
      have lowA := @Nat.mod_mul (2 ^ $fbits) (2 ^ $ebits) ($a).toNat
      have lowB := @Nat.mod_mul (2 ^ $fbits) (2 ^ $ebits) ($b).toNat
      omega))

theorem float_index_order (a b : BitVec 32) :
    BitVec.ult
        (encode 0x80000000 (canonical 0x7f800000 0x007fffff 0x7fc00000 a))
        (encode 0x80000000 (canonical 0x7f800000 0x007fffff 0x7fc00000 b)) =
      referenceLt 0x7f800000 0x007fffff a b := by
  prove_index_order 32 8 23 0x80000000 0x7f800000 0x007fffff 0x7fc00000 a b

theorem double_index_order (a b : BitVec 64) :
    BitVec.ult
        (encode 0x8000000000000000 (canonical 0x7ff0000000000000 0x000fffffffffffff 0x7ff8000000000000 a))
        (encode 0x8000000000000000 (canonical 0x7ff0000000000000 0x000fffffffffffff 0x7ff8000000000000 b)) =
      referenceLt 0x7ff0000000000000 0x000fffffffffffff a b := by
  prove_index_order 64 11 52 0x8000000000000000 0x7ff0000000000000 0x000fffffffffffff 0x7ff8000000000000 a b

private theorem reverse_index_order {width : Nat} (a b : BitVec width) :
    BitVec.ult (~~~a) (~~~b) = BitVec.ult b a := by
  simp only [BitVec.ult_eq_decide, BitVec.toNat_not]
  have ha := a.isLt
  have hb := b.isLt
  rw [decide_eq_decide]
  omega

theorem reverse_float_index_order (a b : BitVec 32) :
    BitVec.ult (~~~a) (~~~b) = BitVec.ult b a := reverse_index_order a b

theorem reverse_double_index_order (a b : BitVec 64) :
    BitVec.ult (~~~a) (~~~b) = BitVec.ult b a := reverse_index_order a b

/-- Without canonicalization, a negative NaN sorts below negative infinity. -/
example : BitVec.ult (encode (0x80000000 : BitVec 32) 0xffc00001) (encode 0x80000000 0xff800000) = true := by decide

end Maryk.FloatingOrder
