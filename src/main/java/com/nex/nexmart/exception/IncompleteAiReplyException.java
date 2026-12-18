package com.nex.nexmart.exception;

/** The model responded but did not complete a usable answer or tool round. */
public class IncompleteAiReplyException extends IllegalStateException {
	public IncompleteAiReplyException(String message) {
		super(message);
	}

	public IncompleteAiReplyException(String message, Throwable cause) {
		super(message, cause);
	}
}
