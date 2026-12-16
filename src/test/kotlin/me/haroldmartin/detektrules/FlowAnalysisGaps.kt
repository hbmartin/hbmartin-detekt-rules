package me.haroldmartin.detektrules

// AvoidMutableCollections 2.0 has no flow analysis: the K1 control-flow engine it used in 1.x doesn't exist under
// detekt 2's Analysis API. Disabled tests and docs/flow-analysis-restoration.md record the behavior to restore.
internal const val NEEDS_FLOW_ANALYSIS = "Needs flow analysis, which AvoidMutableCollections 2.0 doesn't have yet"
