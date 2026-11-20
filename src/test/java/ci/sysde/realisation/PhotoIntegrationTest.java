package ci.sysde.realisation;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import ci.sysde.AbstractIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/** Photos des réalisations : réception idempotente, contrôles, limites, lecture selon le périmètre. */
class PhotoIntegrationTest extends AbstractIntegrationTest {

    @org.springframework.beans.factory.annotation.Value("${sysde.stockage.repertoire}")
    String repertoire;

    private static final OffsetDateTime DEBUT = OffsetDateTime.of(ANNEE, 3, 10, 8, 30, 0, 0, ZoneOffset.UTC);

    @AfterEach
    void rendreLesLimites() {
        jdbc.sql("update util.parametre set valeur = '5' where cle = 'photo.max_par_realisation'").update();
        jdbc.sql("update util.parametre set valeur = '8388608' where cle = 'photo.taille_max_octets'").update();
    }

    /** Un « JPEG » minimal : l'en-tête suffit, le serveur ne décode pas l'image. */
    private static byte[] jpeg(int octetsEnPlus) {
        byte[] b = new byte[4 + octetsEnPlus];
        b[0] = (byte) 0xFF;
        b[1] = (byte) 0xD8;
        b[2] = (byte) 0xFF;
        b[3] = (byte) 0xE0;
        Arrays.fill(b, 4, b.length, (byte) 7);
        return b;
    }

    private static byte[] png() {
        return new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3};
    }

    @SuppressWarnings("unchecked")
    private UUID realisation(Secteur s) {
        var plan = put(s.moC(), "/plannings/mon-planning/lignes", List.of(ligne("PERFECTIONNEMENT_IN_SITU", 3, 10, s, true, null))).getBody();
        UUID ligne = UUID.fromString((String) ((List<Map<String, Object>>) plan.get("lines")).get(0).get("id"));
        UUID id = UUID.randomUUID();
        assertThat(statut(s.moC().put().uri("/realisations/" + id).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("lineId", ligne.toString(), "status", "EN_COURS", "startedAt", DEBUT.toString()))
                .retrieve().toEntity(OBJET))).isEqualTo(HttpStatus.OK);
        return id;
    }

    private org.springframework.http.ResponseEntity<Map<String, Object>> envoyer(RestClient c, UUID realisation, UUID photo, MediaType type, byte[] contenu) {
        return c.put().uri("/realisations/" + realisation + "/photos/" + photo + "?takenAt=2026-03-10T08:45:00Z").contentType(type).body(contenu)
                .retrieve().toEntity(OBJET);
    }

    private long nombre(UUID realisation) {
        return jdbc.sql("select count(*) from planning.photo_realisation where realisation_id = :r").param("r", realisation).query(Long.class).single();
    }

    @Test
    void uneRealisationRecoitSaPhotoEtLeFichierEstGardeHorsBase() {
        Secteur s = secteur("PH", "01");
        UUID r = realisation(s);
        UUID p = UUID.randomUUID();
        byte[] contenu = jpeg(1500);

        var rep = envoyer(s.moC(), r, p, MediaType.IMAGE_JPEG, contenu);

        assertThat(statut(rep)).isEqualTo(HttpStatus.OK);
        assertThat(rep.getBody()).containsEntry("id", p.toString()).containsEntry("realisationId", r.toString())
                .containsEntry("contentType", "image/jpeg").containsEntry("size", contenu.length)
                .containsKeys("takenAt", "receivedAt");
        // la fiche est en base, le fichier dans le stockage, sous la clé enregistrée
        String cle = jdbc.sql("select cle_stockage from planning.photo_realisation where id = :id").param("id", p).query(String.class).single();
        assertThat(cle).isEqualTo("photos/" + r + "/" + p + ".jpg");
        assertThat(Path.of(repertoire).toAbsolutePath().normalize().resolve(cle)).as("fichier présent dans le stockage")
                .exists().hasBinaryContent(contenu);
    }

    @Test
    void renvoyerLaMemePhotoNeLaCreePasDeuxFoisMaisUnAutreContenuEstUnConflit() {
        Secteur s = secteur("PR", "01");
        UUID r = realisation(s);
        UUID p = UUID.randomUUID();
        assertThat(statut(envoyer(s.moC(), r, p, MediaType.IMAGE_JPEG, jpeg(300)))).isEqualTo(HttpStatus.OK);

        assertThat(statut(envoyer(s.moC(), r, p, MediaType.IMAGE_JPEG, jpeg(300)))).as("rejeu identique").isEqualTo(HttpStatus.OK);
        assertThat(nombre(r)).isEqualTo(1L);
        assertThat(statut(envoyer(s.moC(), r, p, MediaType.IMAGE_JPEG, jpeg(301)))).as("autre contenu, même identifiant")
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(nombre(r)).isEqualTo(1L);
    }

    @Test
    void lesPngSontAcceptesEtLeTypeVientDeLEnTeteDuFichier() {
        Secteur s = secteur("PN", "01");
        UUID r = realisation(s);
        var png = envoyer(s.moC(), r, UUID.randomUUID(), MediaType.IMAGE_PNG, png());
        assertThat(statut(png)).isEqualTo(HttpStatus.OK);
        assertThat(png.getBody()).containsEntry("contentType", "image/png");

        // déclaré JPEG mais ce n'est pas une image : refusé, ce que dit le client ne compte pas
        assertThat(statut(envoyer(s.moC(), r, UUID.randomUUID(), MediaType.IMAGE_JPEG, "<script>alert(1)</script>".getBytes())))
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(statut(envoyer(s.moC(), r, UUID.randomUUID(), MediaType.IMAGE_JPEG, new byte[0]))).as("fichier vide")
                .isEqualTo(HttpStatus.BAD_REQUEST);
        // un autre type de contenu n'est pas pris en charge
        assertThat(statut(envoyer(s.moC(), r, UUID.randomUUID(), MediaType.TEXT_PLAIN, jpeg(10)))).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        assertThat(nombre(r)).isEqualTo(1L);
    }

    @Test
    void uneTropGrossePhotoEstRefusee() {
        Secteur s = secteur("PG", "01");
        UUID r = realisation(s);
        jdbc.sql("update util.parametre set valeur = '100' where cle = 'photo.taille_max_octets'").update();

        assertThat(statut(envoyer(s.moC(), r, UUID.randomUUID(), MediaType.IMAGE_JPEG, jpeg(96)))).as("100 octets : accepté").isEqualTo(HttpStatus.OK);
        assertThat(statut(envoyer(s.moC(), r, UUID.randomUUID(), MediaType.IMAGE_JPEG, jpeg(97)))).as("101 octets").isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
        assertThat(nombre(r)).isEqualTo(1L);
    }

    @Test
    void uneRealisationAcceptePeuDePhotosEtLaLimiteSeRegleSansMigration() {
        Secteur s = secteur("PL", "01");
        UUID r = realisation(s);
        for (int i = 0; i < 5; i++) {
            assertThat(statut(envoyer(s.moC(), r, UUID.randomUUID(), MediaType.IMAGE_JPEG, jpeg(10 + i)))).isEqualTo(HttpStatus.OK);
        }
        var sixieme = envoyer(s.moC(), r, UUID.randomUUID(), MediaType.IMAGE_JPEG, jpeg(99));
        assertThat(statut(sixieme)).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat((String) sixieme.getBody().get("message")).contains("au plus 5 photos");
        assertThat(nombre(r)).isEqualTo(5L);

        jdbc.sql("update util.parametre set valeur = '6' where cle = 'photo.max_par_realisation'").update();
        assertThat(statut(envoyer(s.moC(), r, UUID.randomUUID(), MediaType.IMAGE_JPEG, jpeg(99)))).isEqualTo(HttpStatus.OK);
    }

    @Test
    void seulLeTitulaireEnvoieEtLaRealisationDoitExister() {
        Secteur s = secteur("PT", "01");
        UUID r = realisation(s);
        assertThat(statut(envoyer(s.cs(), r, UUID.randomUUID(), MediaType.IMAGE_JPEG, jpeg(10)))).as("un autre compte").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(statut(envoyer(s.moC(), UUID.randomUUID(), UUID.randomUUID(), MediaType.IMAGE_JPEG, jpeg(10)))).as("réalisation inconnue")
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(nombre(r)).isZero();
    }

    @Test
    void laLectureSuitLePerimetreDeLaRealisation() {
        Secteur s = secteur("PV", "01");
        UUID r = realisation(s);
        UUID p = UUID.randomUUID();
        byte[] contenu = jpeg(800);
        assertThat(statut(envoyer(s.moC(), r, p, MediaType.IMAGE_JPEG, contenu))).isEqualTo(HttpStatus.OK);

        // le titulaire et son chef secteur listent et téléchargent
        for (RestClient c : List.of(s.moC(), s.cs())) {
            var liste = c.get().uri("/realisations/" + r + "/photos").retrieve().toEntity(LISTE);
            assertThat(statut(liste)).isEqualTo(HttpStatus.OK);
            assertThat(liste.getBody()).hasSize(1);
            assertThat(liste.getBody().get(0)).containsEntry("id", p.toString());
            var fichier = c.get().uri("/realisations/" + r + "/photos/" + p).retrieve().toEntity(byte[].class);
            assertThat(statut(fichier)).isEqualTo(HttpStatus.OK);
            assertThat(fichier.getHeaders().getContentType()).isEqualTo(MediaType.IMAGE_JPEG);
            assertThat(fichier.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
            assertThat(fichier.getBody()).isEqualTo(contenu);
        }
        // un autre opérateur ne voit ni la liste ni le fichier : la réalisation lui est inconnue
        Secteur autre = secteur("PW", "02");
        assertThat(statut(autre.cs().get().uri("/realisations/" + r + "/photos").retrieve().toEntity(OBJET))).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(statut(autre.cs().get().uri("/realisations/" + r + "/photos/" + p).retrieve().toEntity(OBJET))).isEqualTo(HttpStatus.NOT_FOUND);
        // photo inconnue
        assertThat(statut(s.moC().get().uri("/realisations/" + r + "/photos/" + UUID.randomUUID()).retrieve().toEntity(OBJET)))
                .isEqualTo(HttpStatus.NOT_FOUND);
    }
}
