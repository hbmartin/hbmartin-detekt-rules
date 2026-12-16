package me.haroldmartin.detektrules

// AvoidMutableCollections 2.0 has no flow analysis: the K1 control-flow engine it used in 1.x doesn't exist under
// detekt 2's Analysis API. Tests that need it stay as the specification for restoring it, disabled with this reason.
internal const val NEEDS_FLOW_ANALYSIS = "Needs flow analysis, which AvoidMutableCollections 2.0 doesn't have yet"
