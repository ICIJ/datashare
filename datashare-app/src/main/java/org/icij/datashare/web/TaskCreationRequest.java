package org.icij.datashare.web;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public record TaskCreationRequest(String id, String name, Map<String, Object> args) {
}
