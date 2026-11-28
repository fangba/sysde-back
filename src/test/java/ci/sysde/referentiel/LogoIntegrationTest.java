package ci.sysde.referentiel;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;

import ci.sysde.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

/** Logos : envoi par l'administrateur, contrôle du fichier, lecture par tout compte, paquet de départ du mobile. */
class LogoIntegrationTest extends AbstractIntegrationTest {

    private static byte[] image(String format, int largeur, int hauteur) {
        var sortie = new ByteArrayOutputStream();
        try {
            ImageIO.write(new BufferedImage(largeur, hauteur, BufferedImage.TYPE_INT_RGB), format, sortie);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return sortie.toByteArray();
    }

    private ResponseEntity<Map<String, Object>> envoyer(RestClient c, UUID operateur, MediaType type, byte[] contenu) {
        return c.put().uri("/operateurs/" + operateur + "/logo").contentType(type).body(contenu).retrieve().toEntity(OBJET);
    }

    @Test
    @SuppressWarnings("unchecked")
    void lAdministrateurChargeUnLogoQueLeTerrainRetrouve() {
        Secteur s = secteur("LG", "01");
        UUID op = s.equipe().operateur();
        byte[] png = image("png", 120, 60);

        var envoi = envoyer(admin(), op, MediaType.IMAGE_PNG, png);
        assertThat(statut(envoi)).isEqualTo(HttpStatus.OK);
        String version = (String) envoi.getBody().get("logoVersion");
        assertThat(version).hasSize(64);

        var lu = s.moC().get().uri("/operateurs/" + op + "/logo").retrieve().toEntity(byte[].class);
        assertThat(statut(lu)).isEqualTo(HttpStatus.OK);
        assertThat(lu.getHeaders().getContentType()).isEqualTo(MediaType.IMAGE_PNG);
        assertThat(lu.getBody()).isEqualTo(png);

        // le paquet de départ cite le logo de son opérateur et ceux des organismes
        assertThat(statut(envoyer(admin(), fircaId, MediaType.IMAGE_JPEG, image("jpeg", 40, 40)))).isEqualTo(HttpStatus.OK);
        var paquet = s.moC().get().uri("/mobile/amorcage?annee=" + ANNEE).retrieve().toEntity(OBJET).getBody();
        assertThat((List<Map<String, Object>>) paquet.get("logos"))
                .anySatisfy(l -> assertThat(l).containsEntry("operatorId", op.toString()).containsEntry("version", version))
                .anySatisfy(l -> assertThat(l).containsEntry("operatorId", fircaId.toString()).containsEntry("type", "ORGANISME"));

        // un autre fichier change la version ; le type vient du contenu et non de l'en-tête
        var remplace = envoyer(admin(), op, MediaType.IMAGE_PNG, image("jpeg", 50, 50));
        assertThat((String) remplace.getBody().get("logoVersion")).isNotEqualTo(version);
        assertThat(s.moC().get().uri("/operateurs/" + op + "/logo").retrieve().toEntity(byte[].class).getHeaders().getContentType())
                .isEqualTo(MediaType.IMAGE_JPEG);

        var retrait = admin().delete().uri("/operateurs/" + op + "/logo").retrieve().toEntity(OBJET);
        assertThat(retrait.getBody()).doesNotContainKey("logoVersion");
        assertThat(statut(s.moC().get().uri("/operateurs/" + op + "/logo").retrieve().toEntity(String.class))).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void leFichierEstControleEtLEcritureReserveeAuReferentiel() {
        Secteur s = secteur("LG", "01");
        UUID op = s.equipe().operateur();
        byte[] png = image("png", 10, 10);

        assertThat(statut(envoyer(s.cs(), op, MediaType.IMAGE_PNG, png))).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(statut(envoyer(admin(), op, MediaType.IMAGE_PNG, "<svg/>".getBytes()))).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(statut(envoyer(admin(), op, MediaType.IMAGE_PNG, image("gif", 10, 10)))).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(statut(envoyer(admin(), op, MediaType.IMAGE_PNG, image("png", 4001, 2)))).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(statut(envoyer(admin(), op, MediaType.IMAGE_PNG, new byte[1_048_577]))).isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
        assertThat(statut(envoyer(admin(), UUID.randomUUID(), MediaType.IMAGE_PNG, png))).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
