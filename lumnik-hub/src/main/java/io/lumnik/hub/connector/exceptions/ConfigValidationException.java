package io.lumnik.hub.connector.exceptions;

public class ConfigValidationException extends ConnectorException {
  public ConfigValidationException(String message) { super(message); }
  public ConfigValidationException(String message, Throwable cause) { super(message, cause); }
}
