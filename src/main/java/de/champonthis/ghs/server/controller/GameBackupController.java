package de.champonthis.ghs.server.controller;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import de.champonthis.ghs.server.businesslogic.AccessGuard;
import jakarta.servlet.http.HttpServletRequest;

@RestController
@RequestMapping("backup")
@CrossOrigin(origins = "*")
public class GameBackupController {

	private final String path;
	private final String authorization;
	private final AccessGuard accessGuard;

	public GameBackupController(
			@Value("${ghs-server.backup.path:}") String path,
			@Value("${ghs-server.backup.authorization:}") String authorization,
			AccessGuard accessGuard) {
		this.path = path;
		this.authorization = authorization;
		this.accessGuard = accessGuard;
	}

	@PostMapping(value = "{filename}", consumes = MediaType.APPLICATION_JSON_VALUE)
	public void storeBackup(
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader,
			@PathVariable("filename") String filename, HttpServletRequest request) {
		if (!StringUtils.hasText(path)) {
			throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED);
		}

		if (!StringUtils.hasText(authorization)) {
			throw new ResponseStatusException(HttpStatus.FORBIDDEN);
		}

		String address = request.getRemoteAddr();
		if (accessGuard.blocked(address)) {
			throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
		}

		if (authorizationHeader == null || !MessageDigest.isEqual(authorization.getBytes(StandardCharsets.UTF_8),
				authorizationHeader.getBytes(StandardCharsets.UTF_8))) {
			throw new ResponseStatusException(
					accessGuard.attempt(address) ? HttpStatus.FORBIDDEN : HttpStatus.TOO_MANY_REQUESTS);
		}

		Path file = backupFile(filename);

		// streamed to disk after the authorization, never held in memory, a failed upload keeps the previous file
		Path temp = null;
		try (InputStream in = request.getInputStream()) {
			temp = Files.createTempFile(file.getParent(), ".ghs-backup-", ".tmp");
			Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
			Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
			temp = null;
		} catch (IOException e) {
			e.printStackTrace();
			throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR);
		} finally {
			if (temp != null) {
				try {
					Files.deleteIfExists(temp);
				} catch (IOException e) {
					e.printStackTrace();
				}
			}
		}
	}

	private Path backupFile(String filename) {
		if (!StringUtils.hasText(filename) || filename.contains("/") || filename.contains("\\")) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid filename");
		}
		try {
			Path folder = Paths.get(path).toAbsolutePath().normalize();
			Path file = folder.resolve(filename).normalize();
			if (!folder.equals(file.getParent())) {
				throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid filename");
			}
			return file;
		} catch (InvalidPathException e) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid filename");
		}
	}

}
