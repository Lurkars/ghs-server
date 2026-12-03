package de.champonthis.ghs.server.controller;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("backup")
@CrossOrigin(origins = "*")
public class GameBackupController {

	private final String path;
	private final String authorization;

	public GameBackupController(
			@Value("${ghs-server.backup.path:}") String path,
			@Value("${ghs-server.backup.authorization:}") String authorization) {
		this.path = path;
		this.authorization = authorization;
	}

	@PostMapping(value = "{filename}", consumes = MediaType.APPLICATION_JSON_VALUE)
	public void storeBackup(
			@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader,
			@PathVariable("filename") String filename, @RequestBody String payload) {
		if (!StringUtils.hasText(path)) {
			throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED);
		}

		if (!StringUtils.hasText(authorization)) {
			throw new ResponseStatusException(HttpStatus.FORBIDDEN);
		}

		if (authorizationHeader == null || !MessageDigest.isEqual(authorization.getBytes(StandardCharsets.UTF_8),
				authorizationHeader.getBytes(StandardCharsets.UTF_8))) {
			throw new ResponseStatusException(HttpStatus.FORBIDDEN);
		}

		File file = backupFile(filename);

		try (Writer writer = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file),
				StandardCharsets.UTF_8))) {
			writer.write(payload);
		} catch (IOException e) {
			e.printStackTrace();
			throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR);
		}
	}

	private File backupFile(String filename) {
		if (!StringUtils.hasText(filename) || filename.contains("/") || filename.contains("\\")) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid filename");
		}
		try {
			Path folder = Paths.get(path).toAbsolutePath().normalize();
			Path file = folder.resolve(filename).normalize();
			if (!folder.equals(file.getParent())) {
				throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid filename");
			}
			return file.toFile();
		} catch (InvalidPathException e) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid filename");
		}
	}

}
