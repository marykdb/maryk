import Std

namespace Maryk.PhysicalBackupRetention

structure Manifest where
  id : Nat
  readable : Bool
  files : List Nat
  deriving DecidableEq

-- BackupEngine returns usable physical manifests. Maryk additionally checks its metadata.
-- The input is in ascending ID order, as in purgeOldBackups.
def deletionPlan (inventory : List Manifest) (keep : Nat) : List Manifest :=
  let usable := inventory.filter (·.readable)
  usable.take (usable.length - keep)

def newestReadable (inventory : List Manifest) (keep : Nat) : List Manifest :=
  (inventory.filter (·.readable)).drop ((inventory.filter (·.readable)).length - keep)

theorem unreadable_metadata_never_consumes_a_deletion_slot
    (inventory : List Manifest) (keep : Nat) (m : Manifest)
    (deleted : m ∈ deletionPlan inventory keep) : m.readable = true := by
  have usable : m ∈ inventory.filter (·.readable) := List.mem_of_mem_take deleted
  exact (List.mem_filter.mp usable).2

theorem keeps_exactly_the_requested_number_of_readable_backups
    (inventory : List Manifest) (keep : Nat) :
    (newestReadable inventory keep).length = min keep (inventory.filter (·.readable)).length := by
  simp only [newestReadable, List.length_drop]
  omega

theorem a_readable_recovery_point_survives
    (inventory : List Manifest) (keep : Nat) (positive : 0 < keep)
    (hasBackup : 0 < (inventory.filter (·.readable)).length) :
    0 < (newestReadable inventory keep).length := by
  rw [keeps_exactly_the_requested_number_of_readable_backups]
  omega

theorem plan_and_retained_partition_the_readable_inventory
    (inventory : List Manifest) (keep : Nat) :
    deletionPlan inventory keep ++ newestReadable inventory keep =
      inventory.filter (·.readable) := by
  exact List.take_append_drop _ _

def referenced (inventory : List Manifest) (file : Nat) : Bool :=
  inventory.any fun m => m.files.contains file

def collect (inventory : List Manifest) (files : List Nat) : List Nat :=
  files.filter (referenced inventory)

def Restorable (files : List Nat) (m : Manifest) : Prop :=
  ∀ file ∈ m.files, file ∈ files

theorem collection_preserves_every_retained_manifest
    (inventory : List Manifest) (files : List Nat) (m : Manifest)
    (retained : m ∈ inventory) (original : Restorable files m) :
    Restorable (collect inventory files) m := by
  intro file needed
  apply List.mem_filter.mpr
  refine ⟨original file needed, List.any_eq_true.mpr ⟨m, retained, ?_⟩⟩
  simpa using needed

/-- After each committed manifest removal, cleanup may run or may be interrupted.
    A manifest retained throughout must still have all its files. -/
def cleanAtEachCut (files : List Nat) (inventories : List (List Manifest)) : List Nat :=
  inventories.foldl (fun available inventory => collect inventory available) files

theorem cleanup_restarts_preserve_shared_files
    (inventories : List (List Manifest)) (files : List Nat) (m : Manifest)
    (retained : ∀ inventory ∈ inventories, m ∈ inventory)
    (original : Restorable files m) : Restorable (cleanAtEachCut files inventories) m := by
  induction inventories generalizing files with
  | nil => exact original
  | cons inventory rest ih =>
    apply ih
    · intro remaining member
      exact retained remaining (List.mem_cons_of_mem _ member)
    · exact collection_preserves_every_retained_manifest inventory files m
        (retained inventory (by simp)) original

private def first : Manifest := ⟨1, true, [10, 20]⟩
private def second : Manifest := ⟨2, true, [10, 21]⟩
private def future : Manifest := ⟨3, false, [10, 20]⟩

example : (deletionPlan [first, second, future] 1).map (·.id) = [1] := by decide
example : (newestReadable [first, second, future] 1).map (·.id) = [2] := by decide
example : cleanAtEachCut [10, 20, 21] [[second, future], [second]] = [10, 21] := by decide

end Maryk.PhysicalBackupRetention
