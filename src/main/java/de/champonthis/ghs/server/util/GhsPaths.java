package de.champonthis.ghs.server.util;

import java.io.File;

public final class GhsPaths {

	private GhsPaths() {
	}

	/** configuration and data folder in the user home */
	public static File ghsFolder() {
		return new File(System.getProperty("user.home"), ".ghs");
	}

	/** installed client */
	public static File clientFolder() {
		return new File(ghsFolder(), "gloomhavensecretariat");
	}

}
