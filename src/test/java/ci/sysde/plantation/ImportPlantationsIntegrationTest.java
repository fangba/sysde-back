package ci.sysde.plantation;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import ci.sysde.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;

/** Import de plantations par CSV ou GeoJSON : simulation, vrai import, mises à jour, refus ligne par ligne, avertissements. */
class ImportPlantationsIntegrationTest extends AbstractIntegrationTest {

    private ResponseEntity<Map<String, Object>> importer(RestClient c, String nom, String contenu, boolean simulation) {
        var corps = new LinkedMultiValueMap<String, Object>();
        corps.add("file", new ByteArrayResource(contenu.getBytes(StandardCharsets.UTF_8)) {
            @Override
            public String getFilename() {
                return nom;
            }
        });
        return c.post().uri("/plantations/import?simulation=" + simulation).contentType(MediaType.MULTIPART_FORM_DATA).body(corps)
                .retrieve().toEntity(OBJET);
    }

    private int numero(UUID lot) {
        return jdbc.sql("select numero from referentiel.lot where id = :id").param("id", lot).query(Integer.class).single();
    }

    private long nombre(String prefixe) {
        return jdbc.sql("select count(*) from plantation.plantation where code_plantation like :p and supprime_le is null")
                .param("p", prefixe + "%").query(Long.class).single();
    }

    @SuppressWarnings("unchecked")
    @Test
    void laSimulationNEcritRienEtLeVraiImportAccepteLesLignesValidesSeulement() {
        Secteur s = secteur("PI", "01");
        Secteur autre = secteur("PJ", "03");
        int lot = numero(s.equipe().lots().get(0));
        int lotEtranger = numero(autre.equipe().lots().get(0));
        String p = "I" + UUID.randomUUID().toString().substring(0, 5) + "-";
        String csv = """
                nom_plantation;ref_lot;code_plantation;num_nat_plantation;num_nat_planteur;contact_planteur;type_piece_planteur;annee_planting;annee_saignee;superficie_declaree_ha
                Une;%d;%s1;%s1;PL-1;0700000001;CNI;2012;2019;12,5
                Deux;%d;%s2;%s2;PL-1;0700000002;Carte consulaire;2010;;8
                Trois;%d;%s3;;;;;;;
                Quatre;%d;%s4;;;;Permis;;;
                Cinq;%d;%s5;;;;;2015;2010;
                ;%d;%s6;;;;;;;
                """.formatted(lot, p, p, lot, p, p, lotEtranger, p, lot, p, lot, p, lot, p);

        long avant = nombre(p);
        var simulation = importer(s.cs(), "plantations.csv", csv, true);
        assertThat(statut(simulation)).isEqualTo(HttpStatus.OK);
        var r = simulation.getBody();
        assertThat(r).containsEntry("simulation", true).containsEntry("total", 6).containsEntry("created", 2).containsEntry("updated", 0)
                .containsEntry("rejected", 4);
        var rejets = (List<Map<String, Object>>) r.get("rejections");
        assertThat(rejets).extracting(x -> x.get("line")).containsExactly(4, 5, 6, 7);
        assertThat(rejets.get(0).get("reason").toString()).contains("hors de votre périmètre");
        assertThat(rejets.get(1).get("reason").toString()).contains("Type de pièce inconnu");
        assertThat(rejets.get(2).get("reason").toString()).contains("saignée");
        assertThat(rejets.get(3).get("reason").toString()).contains("nom");
        // le même planteur apparaît avec deux contacts : avertissement, rien n'est bloqué
        assertThat((List<String>) r.get("warnings")).hasSize(1);
        assertThat(r.get("warnings").toString()).contains("PL-1").contains("2 contacts");
        assertThat(nombre(p)).as("la simulation n'écrit rien").isEqualTo(avant);

        var reel = importer(s.cs(), "plantations.csv", csv, false).getBody();
        assertThat(reel).containsEntry("simulation", false).containsEntry("created", 2).containsEntry("rejected", 4);
        assertThat(nombre(p)).isEqualTo(avant + 2);
        // la carte consulaire a été reconnue, la virgule décimale aussi
        assertThat(jdbc.sql("select type_piece_planteur from plantation.plantation where code_plantation = :c and supprime_le is null")
                .param("c", p + "2").query(String.class).single()).isEqualTo("CARTE_CONSULAIRE");
        assertThat(jdbc.sql("select superficie_declaree_ha from plantation.plantation where code_plantation = :c and supprime_le is null")
                .param("c", p + "1").query(java.math.BigDecimal.class).single()).isEqualByComparingTo("12.5");

        // rejoué : les deux plantations connues sont mises à jour, pas dupliquées
        var rejoue = importer(s.cs(), "plantations.csv", csv, false).getBody();
        assertThat(rejoue).containsEntry("created", 0).containsEntry("updated", 2).containsEntry("rejected", 4);
        assertThat(nombre(p)).isEqualTo(avant + 2);
    }

    @SuppressWarnings("unchecked")
    @Test
    void unGeoJsonPorteLesProprietesEtLeContour() {
        Secteur s = secteur("PI", "01");
        int lot = numero(s.equipe().lots().get(0));
        String p = "G" + UUID.randomUUID().toString().substring(0, 5) + "-";
        String geojson = """
                {"type":"FeatureCollection","features":[
                  {"type":"Feature","properties":{"nom_plantation":"Avec contour","ref_lot":%d,"code_plantation":"%s1","annee_planting":2012},
                   "geometry":{"type":"Polygon","coordinates":[[[-4.0,5.3],[-3.99,5.3],[-3.99,5.31],[-4.0,5.31],[-4.0,5.3]]]}},
                  {"type":"Feature","properties":{"nom_plantation":"Sans contour","ref_lot":"%d","code_plantation":"%s2"},"geometry":null},
                  {"type":"Feature","properties":{"nom_plantation":"Contour invalide","ref_lot":%d,"code_plantation":"%s3"},
                   "geometry":{"type":"Polygon","coordinates":[[[-4.0,5.0],[-3.999,5.001],[-3.999,5.0],[-4.0,5.001],[-4.0,5.0]]]}}
                ]}
                """.formatted(lot, p, lot, p, lot, p);
        var r = importer(s.cs(), "plantations.geojson", geojson, false).getBody();
        assertThat(r).containsEntry("created", 2).containsEntry("rejected", 1);
        assertThat(((List<Map<String, Object>>) r.get("rejections")).get(0)).containsEntry("line", 3);
        assertThat(jdbc.sql("select count(*) from plantation.plantation where code_plantation = :c and geom is not null and supprime_le is null")
                .param("c", p + "1").query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbc.sql("select count(*) from plantation.plantation where code_plantation = :c and geom is null and supprime_le is null")
                .param("c", p + "2").query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    void ilFautLeDroitUnFichierLisibleEtLeBonFormat() {
        Secteur s = secteur("PI", "01");
        assertThat(statut(importer(s.moC(), "x.csv", "nom_plantation;ref_lot\nA;1\n", true))).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(statut(importer(s.cs(), "x.csv", "colonne;autre\nA;1\n", true))).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(statut(importer(s.cs(), "x.geojson", "{pas du json", true))).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(statut(importer(s.cs(), "x.csv", "nom_plantation;ref_lot\n", true))).isEqualTo(HttpStatus.BAD_REQUEST);
        // l'administrateur importe dans n'importe quel lot
        int lot = numero(s.equipe().lots().get(1));
        String code = "ADM" + UUID.randomUUID().toString().substring(0, 5);
        var r = importer(admin(), "x.csv", "nom_plantation;ref_lot;code_plantation\nAdmin;" + lot + ";" + code + "\n", false).getBody();
        assertThat(r).containsEntry("created", 1).containsEntry("rejected", 0);
    }
}
