package de.champonthis.ghs.server.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import de.champonthis.ghs.server.entity.Game;

public interface GameRepository extends JpaRepository<Game, Long> {

	@Modifying
	@Transactional
	@Query("update Game g set g.game = :game where g.id = :id")
	int updateGame(@Param("id") long id, @Param("game") String game);

}
