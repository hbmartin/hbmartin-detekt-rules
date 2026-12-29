package me.haroldmartin.detektrules

// Test snippets can extend this class, but a rule that reads only the snippet's file can't see what it declares.
open class ParentInAnotherFile {
    interface Contract
}
