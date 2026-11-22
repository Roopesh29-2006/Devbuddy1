package com.proofix.runner.graph;

/** One parsed source of the user's code: where it is, its hash, its module and its summary. */
public record SourceUnit(String path, String sha256, String module, String stackPath, GraphSummary summary) {}
