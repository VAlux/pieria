package dev.alvo.pieria.documents.read;

/** What a reader is given: the bytes plus where they came from. File name and url may be null. */
public record ReadInput(byte[] bytes, String fileName, String url, ReadLimits limits) {}
