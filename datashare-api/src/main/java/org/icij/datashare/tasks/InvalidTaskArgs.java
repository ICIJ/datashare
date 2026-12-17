package org.icij.datashare.tasks;

public class InvalidTaskArgs extends IllegalArgumentException {
    public InvalidTaskArgs(String message) {
        super(message);
    }
}
