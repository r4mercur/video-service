package com.bjarne.videoservice.urlimport.service;

/** Result of a finished URL_IMPORT job: where the source now lives and how big it is. */
public record ImportOutcome(String sourceKey, long sizeBytes) {
}
