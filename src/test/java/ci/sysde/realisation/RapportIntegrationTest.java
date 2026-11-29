package ci.sysde.realisation;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import ci.sysde.AbstractIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

/** Rapports de visite de plantation : réception, rejeu, versions, signatures, fichier, périmètre, suivi et préremplissage. */
class RapportIntegrationTest extends AbstractIntegrationTest {

    private static final LocalDate JOUR = LocalDate.of(ANNEE, 1, 2);

    private static final OffsetDateTime DEBUT = JOUR.atTime(8, 0).atOffset(ZoneOffset.UTC);

    @AfterEach
    void rendreLaLimite() {
        jdbc.sql("update util.parametre set valeur = '2097152' where cle = 'rapport.taille_max_octets'").update();
    }

    private static byte[] pdf(String corps) {
        return ("%PDF-1.7\n" + corps).getBytes(StandardCharsets.UTF_8);
    }

    private static String numero() {
        return "SAPH-CO-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    /** Une visite (ou une autre activité) planifiée, validée et réalisée par le moniteur. */
    @SuppressWarnings("unchecked")
    private UUID realisation(Secteur s, String activite, boolean plantation) {
        var ligne = ligne(activite, 1, 2, s, true, plantation ? "RA-" + UUID.randomUUID().toString().substring(0, 6) : null);
        var plan = put(s.moC(), "/plannings/mon-planning/lignes", List.of(ligne)).getBody();
        post(s.moC(), "/plannings/mon-planning/soumission");
        s.cs().post().uri("/plannings/" + plan.get("id") + "/validation").contentType(MediaType.APPLICATION_JSON).body(Map.of())
                .retrieve().toBodilessEntity();
        UUID id = UUID.randomUUID();
        var corps = Map.of("lineId", ((List<Map<String, Object>>) plan.get("lines")).get(0).get("id"), "status", "TERMINEE",
                "startedAt", DEBUT.toString(), "endedAt", DEBUT.plusHours(1).toString());
        assertThat(statut(s.moC().put().uri("/realisations/" + id).contentType(MediaType.APPLICATION_JSON).body(corps)
                .retrieve().toEntity(OBJET))).isEqualTo(HttpStatus.OK);
        return id;
    }

    private static Map<String, Object> contenu(boolean planteurPresent, boolean planteurSigne, String controleur, boolean visa) {
        var c = new HashMap<String, Object>();
        c.put("header", Map.of("visitDate", JOUR.toString(), "startTime", "08:00", "planterName", "Kouadio Aya",
                "position", Map.of("latitude", 5.4671, "longitude", -3.2074, "altitudeM", 42)));
        c.put("parcels", List.of(Map.of("plantedYear", 2013, "hectares", 3.2, "cloneName", "PB 217", "liveTrees", 1540)));
        c.put("findings", Map.of("PROFONDEUR", "BON", "PENTE", "MOYEN", "BLESSURE", "MAUVAIS"));
        c.put("recommendations", List.of(Map.of("finding", "Blessures", "action", "Reprise du geste")));
        c.put("reporter", Map.of("name", "Dev Contrôleur", "role", "Contrôleur ordinaire", "signed", true));
        c.put("planter", Map.of("present", planteurPresent, "signed", planteurSigne));
        var ctrl = new HashMap<String, Object>(Map.of("signed", visa));
        if (controleur != null) {
            ctrl.put("name", controleur);
        }
        c.put("controller", ctrl);
        return c;
    }

    private static Map<String, Object> rapport(String numero, Map<String, Object> contenu) {
        return Map.of("number", numero, "model", "VISITE_PLANTATION", "modelVersion", 1,
                "establishedAt", DEBUT.plusHours(1).toString(), "content", contenu);
    }

    private ResponseEntity<Map<String, Object>> envoyer(RestClient c, UUID r, int version, Object corps) {
        return c.put().uri("/realisations/" + r + "/rapport/" + version).contentType(MediaType.APPLICATION_JSON).body(corps)
                .retrieve().toEntity(OBJET);
    }

    private ResponseEntity<Map<String, Object>> envoyerPdf(RestClient c, UUID r, int version, byte[] corps) {
        return c.put().uri("/realisations/" + r + "/rapport/" + version + "/pdf").contentType(MediaType.APPLICATION_PDF).body(corps)
                .retrieve().toEntity(OBJET);
    }

    private ResponseEntity<byte[]> telecharger(RestClient c, UUID r, int version) {
        return c.get().uri("/realisations/" + r + "/rapport/" + version + "/pdf").retrieve().toEntity(byte[].class);
    }

    private ResponseEntity<Map<String, Object>> lire(RestClient c, UUID r) {
        return c.get().uri("/realisations/" + r + "/rapport").retrieve().toEntity(OBJET);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> ligneDuSuivi(Secteur s, UUID r) {
        var suivi = s.moC().get().uri("/realisations/suivi?annee=" + ANNEE).retrieve().toEntity(OBJET).getBody();
        return ((List<Map<String, Object>>) suivi.get("activities")).stream()
                .filter(a -> r.toString().equals(a.get("realisationId"))).findFirst().orElseThrow();
    }

    @Test
    @SuppressWarnings("unchecked")
    void lesDonneesPuisLePdfArriventEtSeRenvoientSansEffet() {
        Secteur s = secteur("RA", "02");
        UUID r = realisation(s, "VISITE_PLANTATION", true);
        String numero = numero();
        assertThat(ligneDuSuivi(s, r)).containsEntry("reportStatus", "AUCUN").doesNotContainKey("reportWithoutVisa");
        assertThat(statut(lire(s.moC(), r))).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(statut(envoyerPdf(s.moC(), r, 1, pdf("a")))).as("le PDF sans ses données").isEqualTo(HttpStatus.NOT_FOUND);

        var corps = rapport(numero, contenu(true, true, null, false));
        var recu = envoyer(s.moC(), r, 1, corps);
        assertThat(statut(recu)).as("envoi " + recu.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(recu.getBody()).containsEntry("number", numero).containsEntry("version", 1).containsEntry("hasPdf", false)
                .containsEntry("controllerSigned", false);
        assertThat(statut(envoyer(s.moC(), r, 1, corps))).as("rejeu").isEqualTo(HttpStatus.OK);
        assertThat(ligneDuSuivi(s, r)).containsEntry("reportStatus", "PDF_ATTENDU").containsEntry("reportWithoutVisa", true);
        assertThat(statut(telecharger(s.moC(), r, 1))).isEqualTo(HttpStatus.NOT_FOUND);

        byte[] fichier = pdf("version une");
        assertThat(statut(envoyerPdf(s.moC(), r, 1, fichier))).isEqualTo(HttpStatus.OK);
        assertThat(statut(envoyerPdf(s.moC(), r, 1, fichier))).as("rejeu").isEqualTo(HttpStatus.OK);
        assertThat(statut(envoyerPdf(s.moC(), r, 1, pdf("autre")))).isEqualTo(HttpStatus.CONFLICT);
        assertThat(statut(envoyer(s.moC(), r, 1, rapport(numero, contenu(false, false, null, false))))).isEqualTo(HttpStatus.CONFLICT);

        var lu = lire(s.cs(), r).getBody();
        assertThat(lu).containsEntry("hasPdf", true).containsEntry("pdfSize", fichier.length);
        var c = (Map<String, Object>) lu.get("content");
        assertThat((Map<String, Object>) c.get("findings")).containsEntry("PENTE", "MOYEN");
        assertThat((Map<String, Object>) c.get("header")).containsEntry("planterName", "Kouadio Aya");

        var pdf = telecharger(s.seC(), r, 1);
        assertThat(statut(pdf)).isEqualTo(HttpStatus.OK);
        assertThat(pdf.getBody()).isEqualTo(fichier);
        assertThat(pdf.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PDF);
        assertThat(pdf.getHeaders().getContentDisposition().getFilename()).isEqualTo(numero + "-v1.pdf");
        assertThat(ligneDuSuivi(s, r)).containsEntry("reportStatus", "DISPONIBLE");

        String cle = jdbc.sql("select pdf_cle from planning.rapport_visite where realisation_id = :r").param("r", r).query(String.class).single();
        assertThat(cle).startsWith("rapports/" + s.equipe().operateur() + "/" + ANNEE + "/01/" + r + "/v1-").endsWith(".pdf");
    }

    @Test
    void uneCorrectionEstUneNouvelleVersionSousLeMemeNumero() {
        Secteur s = secteur("RB", "02");
        UUID r = realisation(s, "VISITE_PLANTATION", true);
        String numero = numero();
        envoyer(s.moC(), r, 1, rapport(numero, contenu(false, false, null, false)));
        envoyerPdf(s.moC(), r, 1, pdf("un"));

        assertThat(statut(envoyer(s.moC(), r, 2, rapport(numero(), contenu(false, false, "N'Dri Paul", true))))).as("autre numéro")
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(statut(envoyer(s.moC(), r, 2, rapport(numero, contenu(false, false, "N'Dri Paul", true))))).isEqualTo(HttpStatus.OK);
        assertThat(lire(s.moC(), r).getBody()).containsEntry("version", 2).containsEntry("controllerSigned", true).containsEntry("hasPdf", false);
        assertThat(ligneDuSuivi(s, r)).containsEntry("reportStatus", "PDF_ATTENDU").containsEntry("reportWithoutVisa", false);
        assertThat(telecharger(s.moC(), r, 1).getBody()).as("l'ancienne version reste").isEqualTo(pdf("un"));

        envoyer(s.moC(), r, 4, rapport(numero, contenu(false, false, null, false)));
        assertThat(statut(envoyer(s.moC(), r, 3, rapport(numero, contenu(false, false, null, false))))).as("version dépassée")
                .isEqualTo(HttpStatus.CONFLICT);

        UUID autre = realisation(secteur("RB", "02"), "VISITE_PLANTATION", true);
        assertThat(statut(envoyer(s.moC(), autre, 1, rapport(numero, contenu(false, false, null, false))))).as("réalisation d'un autre")
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void leNumeroNeSertQuUneFois() {
        Secteur s = secteur("RN", "02");
        Secteur t = secteur("RN", "02");
        String numero = numero();
        assertThat(statut(envoyer(s.moC(), realisation(s, "VISITE_PLANTATION", true), 1, rapport(numero, contenu(false, false, null, false)))))
                .isEqualTo(HttpStatus.OK);
        assertThat(statut(envoyer(t.moC(), realisation(t, "VISITE_PLANTATION", true), 1, rapport(numero, contenu(false, false, null, false)))))
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void lesSignaturesSontCoherentesEtLeVisaFacultatif() {
        Secteur s = secteur("RS", "02");
        UUID r = realisation(s, "VISITE_PLANTATION", true);
        String numero = numero();
        assertThat(statut(envoyer(s.moC(), r, 1, rapport(numero, contenu(true, false, null, false))))).as("planteur présent non signé")
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(statut(envoyer(s.moC(), r, 1, rapport(numero, contenu(false, true, null, false))))).as("signature sans personne")
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(statut(envoyer(s.moC(), r, 1, rapport(numero, contenu(false, false, null, true))))).as("visa sans nom")
                .isEqualTo(HttpStatus.BAD_REQUEST);
        var sansRapporteur = contenu(false, false, null, false);
        sansRapporteur.put("reporter", Map.of("name", "X", "signed", false));
        assertThat(statut(envoyer(s.moC(), r, 1, rapport(numero, sansRapporteur)))).isEqualTo(HttpStatus.BAD_REQUEST);
        var note = contenu(false, false, null, false);
        note.put("findings", Map.of("PENTE", "PASSABLE"));
        assertThat(statut(envoyer(s.moC(), r, 1, rapport(numero, note)))).isEqualTo(HttpStatus.BAD_REQUEST);
        var tropDeParcelles = contenu(false, false, null, false);
        tropDeParcelles.put("parcels", List.of(Map.of(), Map.of(), Map.of(), Map.of()));
        assertThat(statut(envoyer(s.moC(), r, 1, rapport(numero, tropDeParcelles)))).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(statut(envoyer(s.moC(), r, 1, rapport(numero, contenu(false, false, null, false))))).as("planteur absent, sans visa")
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    void leFichierEstUnPdfDeTailleRaisonnable() {
        Secteur s = secteur("RF", "02");
        UUID r = realisation(s, "VISITE_PLANTATION", true);
        envoyer(s.moC(), r, 1, rapport(numero(), contenu(false, false, null, false)));

        assertThat(statut(envoyerPdf(s.moC(), r, 1, "<html>non</html>".getBytes(StandardCharsets.UTF_8)))).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(statut(s.moC().put().uri("/realisations/" + r + "/rapport/1/pdf").contentType(MediaType.TEXT_PLAIN).body("x")
                .retrieve().toEntity(OBJET))).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        jdbc.sql("update util.parametre set valeur = '20' where cle = 'rapport.taille_max_octets'").update();
        assertThat(statut(envoyerPdf(s.moC(), r, 1, pdf("beaucoup trop long pour la limite")))).isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
    }

    @Test
    void seuleUneVisiteDePlantationTermineeAUnRapportEtHorsPerimetreOnNeLeVoitPas() {
        Secteur s = secteur("RP", "02");
        UUID formation = realisation(s, "PERFECTIONNEMENT_IN_SITU", false);
        assertThat(statut(envoyer(s.moC(), formation, 1, rapport(numero(), contenu(false, false, null, false)))))
                .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);

        Secteur t = secteur("RP", "02");
        UUID visite = realisation(t, "VISITE_PLANTATION", true);
        envoyer(t.moC(), visite, 1, rapport(numero(), contenu(false, false, null, false)));
        envoyerPdf(t.moC(), visite, 1, pdf("t"));
        // le collègue moniteur de l'autre équipe ne la voit pas
        assertThat(statut(lire(s.moC(), visite))).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(statut(telecharger(s.moC(), visite, 1))).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @SuppressWarnings("unchecked")
    void leMobileRecoitDeQuoiPreremplirLeRapportSansLesDonneesSensibles() {
        Secteur s = secteur("RM", "02");
        UUID r = realisation(s, "VISITE_PLANTATION", true);
        jdbc.sql("update plantation.plantation set contact_planteur = '0700000009', num_piece_planteur = 'PIECE-9', num_nat_planteur = 'NAT-7'"
                + " where id_plantation = (select l.plantation_id from planning.realisation r join planning.ligne_planning l on l.id = r.ligne_id where r.id = :r)")
                .param("r", r).update();

        var b = s.moC().get().uri("/mobile/amorcage?annee=" + ANNEE).retrieve().toEntity(OBJET).getBody();
        var fiches = (List<Map<String, Object>>) b.get("visitSheets");
        assertThat(fiches).singleElement().satisfies(f -> {
            assertThat(f).containsEntry("village", "Village").containsEntry("cloneName", "PB260").containsEntry("planterNumber", "NAT-7")
                    .containsEntry("plantedYear", 2015).containsEntry("tappingYear", 2018).containsKeys("planterName", "sectorName", "lot");
            assertThat((List<Map<String, Object>>) f.get("programme")).singleElement()
                    .satisfies(v -> assertThat(v).containsEntry("plannedOn", JOUR.toString()).containsEntry("doneOn", JOUR.toString()));
        });
        assertThat(b.toString()).doesNotContain("0700000009").doesNotContain("PIECE-9");
    }
}
