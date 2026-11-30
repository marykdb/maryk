import Std

namespace Maryk.GeoCoverage

/-- One geohash axis. Equality with a split goes to the upper cell. -/
def cell : Nat → Int → Int → Int → Nat
  | 0, _, _, _ => 0
  | depth + 1, lower, upper, point =>
    let middle := (lower + upper) / 2
    if point < middle then cell depth lower middle point
    else 2 ^ depth + cell depth middle upper point

theorem cell_fits (depth : Nat) (lower upper point : Int) :
    cell depth lower upper point < 2 ^ depth := by
  induction depth generalizing lower upper with
  | zero => simp [cell]
  | succ depth ih =>
    simp only [cell, Nat.pow_succ]
    split
    · have smaller := ih lower ((lower + upper) / 2)
      omega
    · have smaller := ih ((lower + upper) / 2) upper
      omega

theorem cell_monotone (depth : Nat) (lower upper a b : Int) (ordered : a ≤ b) :
    cell depth lower upper a ≤ cell depth lower upper b := by
  induction depth generalizing lower upper with
  | zero => simp [cell]
  | succ depth ih =>
    simp only [cell]
    split <;> split
    · exact ih lower ((lower + upper) / 2)
    · have fits := cell_fits depth lower ((lower + upper) / 2) a
      omega
    · omega
    · exact Nat.add_le_add_left (ih ((lower + upper) / 2) upper) _

def insideLongitude (west east point : Int) : Prop :=
  if west ≤ east then west ≤ point ∧ point ≤ east else west ≤ point ∨ point ≤ east

/-- The two persisted representations of the antimeridian must both be in
    the candidate range whenever an endpoint is on that meridian. -/
def polygonCandidateWest (west : Int) : Int := if west = -180 then 180 else west
def polygonCandidateEast (east : Int) : Int := if east = 180 then -180 else east

/-- A point tested in the continuous longitude interval of a polygon has
    a matching signed candidate range. Broader intervals use all longitudes. -/
theorem lifted_polygon_longitude_is_in_candidate_range (west east point turns copy : Int)
    (westSigned : -180 ≤ west ∧ west ≤ 180) (eastSigned : -180 ≤ east ∧ east ≤ 180)
    (pointSigned : -180 ≤ point ∧ point ≤ 180)
    (span : east + 360 * turns - west < 360)
    (within : west ≤ point + 360 * copy ∧ point + 360 * copy ≤ east + 360 * turns) :
    insideLongitude (polygonCandidateWest west) (polygonCandidateEast east) point := by
  unfold polygonCandidateWest polygonCandidateEast insideLongitude
  by_cases w : west = -180 <;> by_cases e : east = 180 <;> simp only [w, e, ite_true, ite_false] <;> split <;> omega

-- A vertex-only largest gap can remove part of a wide ring's continuous edge.
example : ¬ insideLongitude 135 (-5) 70 ∧ insideLongitude (-135) 135 70 := by simp [insideLongitude]

/-- Great-circle distance uses the longitude difference modulo one turn. -/
theorem spherical_longitude_ignores_full_turns (point center turns : Int) :
    (point + 360 * turns - center) % 360 = (point - center) % 360 := by omega

example : ((180 : Int) - (-180)) % 360 = 0 ∧ insideLongitude 180 (-180) 180 ∧
    insideLongitude 180 (-180) (-180) := by simp [insideLongitude]

/-- Crossing the antimeridian produces two longitude index intervals. -/
theorem longitude_candidates_cover (depth : Nat) (lower upper west east point : Int)
    (inside : insideLongitude west east point) :
    let index := cell depth lower upper
    if west ≤ east then index west ≤ index point ∧ index point ≤ index east
    else (index west ≤ index point ∧ index point < 2 ^ depth) ∨ index point ≤ index east := by
  by_cases ordered : west ≤ east
  · simp [insideLongitude, ordered] at inside
    simpa [ordered] using ⟨cell_monotone depth lower upper west point inside.1,
      cell_monotone depth lower upper point east inside.2⟩
  · simp [insideLongitude, ordered] at inside
    simp only [ite_eq_right ordered]
    rcases inside with afterWest | beforeEast
    · exact Or.inl ⟨cell_monotone depth lower upper west point afterWest, cell_fits depth lower upper point⟩
    · exact Or.inr (cell_monotone depth lower upper point east beforeEast)

theorem box_cell_is_a_candidate (latitudeDepth longitudeDepth : Nat)
    (south north west east latitude longitude : Int)
    (withinLatitude : south ≤ latitude ∧ latitude ≤ north)
    (withinLongitude : insideLongitude west east longitude) :
    let latIndex := cell latitudeDepth (-90) 90
    let lonIndex := cell longitudeDepth (-180) 180
    (latIndex south ≤ latIndex latitude ∧ latIndex latitude ≤ latIndex north) ∧
    (if west ≤ east then lonIndex west ≤ lonIndex longitude ∧ lonIndex longitude ≤ lonIndex east
     else (lonIndex west ≤ lonIndex longitude ∧ lonIndex longitude < 2 ^ longitudeDepth) ∨ lonIndex longitude ≤ lonIndex east) :=
  ⟨⟨cell_monotone latitudeDepth (-90) 90 south latitude withinLatitude.1,
    cell_monotone latitudeDepth (-90) 90 latitude north withinLatitude.2⟩,
    longitude_candidates_cover longitudeDepth (-180) 180 west east longitude withinLongitude⟩

/-- Every precision makes the same decisions for its leading splits. -/
def path : Nat → Int → Int → Int → List Bool
  | 0, _, _, _ => []
  | depth + 1, lower, upper, point =>
    let middle := (lower + upper) / 2
    if point < middle then false :: path depth lower middle point
    else true :: path depth middle upper point

private theorem path_length (depth : Nat) (lower upper point : Int) :
    (path depth lower upper point).length = depth := by
  induction depth generalizing lower upper with
  | zero => rfl
  | succ depth ih =>
    simp only [path]
    split <;> simp [ih]

def pathRank : List Bool → Nat
  | [] => 0
  | bit :: rest => (if bit then 2 ^ rest.length else 0) + pathRank rest

theorem cell_is_path_rank (depth : Nat) (lower upper point : Int) :
    pathRank (path depth lower upper point) = cell depth lower upper point := by
  induction depth generalizing lower upper with
  | zero => rfl
  | succ depth ih =>
    simp only [path, cell]
    split <;> simp [pathRank, path_length, ih]

theorem coarser_cell_is_a_prefix (depth extra : Nat) (lower upper point : Int) :
    (path (depth + extra) lower upper point).take depth = path depth lower upper point := by
  induction depth generalizing lower upper with
  | zero => rfl
  | succ depth ih =>
    rw [Nat.succ_add]
    simp only [path]
    split <;> simp [ih]

def interleave : List Bool → List Bool → List Bool
  | longitude :: longitudes, latitude :: latitudes =>
    longitude :: latitude :: interleave longitudes latitudes
  | _, _ => []

theorem interleave_coarser_prefix (depth : Nat) (longitude latitude : List Bool) :
    (interleave longitude latitude).take (2 * depth) =
      interleave (longitude.take depth) (latitude.take depth) := by
  induction depth generalizing longitude latitude with
  | zero => rfl
  | succ depth ih =>
    cases longitude <;> cases latitude <;> simp [interleave, Nat.mul_succ, ih]

/-- Clamping an interval constructed around the original center keeps it in
    the interval, including the zero-radius case. -/
theorem clamped_radius_contains_center (lower upper center delta : Int)
    (inside : lower ≤ center ∧ center ≤ upper) (nonnegative : 0 ≤ delta) :
    max lower (center - delta) ≤ center ∧ center ≤ min upper (center + delta) := by
  omega

/-- Pruning to the cover preserves the exact residual query, provided the
    geographic bounding box contains every point accepted by that residual. -/
theorem residual_after_cover {Row : Type} (rows : List Row)
    (candidate matchesRadius : Row → Bool)
    (within : ∀ row, matchesRadius row = true → candidate row = true) :
    (rows.filter candidate).filter matchesRadius = rows.filter matchesRadius := by
  rw [List.filter_filter]
  apply List.filter_congr
  intro row _
  cases keep : matchesRadius row
  · simp
  · simp [within row keep]

theorem geographic_cover_preserves_conjunction {Row : Type} (rows : List Row)
    (cover geographic residual : Row → Bool)
    (within : ∀ row, geographic row = true → cover row = true) :
    (rows.filter cover).filter (fun row => geographic row && residual row) =
      rows.filter (fun row => geographic row && residual row) := by
  apply residual_after_cover
  intro row accepted
  exact within row ((Bool.and_eq_true_iff.mp accepted).1)

end Maryk.GeoCoverage
