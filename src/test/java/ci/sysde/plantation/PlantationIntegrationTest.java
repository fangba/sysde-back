package ci.sysde.plantation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import ci.sysde.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/** Plantations et carte : territoire, affectation à une section, plantations détruites, contours. */
class PlantationIntegrationTest extends AbstractIntegrationTest {

    /** Un carré d'environ un kilomètre (longitude latitude), commençant en (latitude 5.30, longitude -4.00). */
    private static final String CARRE = "POLYGON((-4.00 5.30, -3.99 5.30, -3.99 5.31, -4.00 5.31, -4.00 5.30))";

    private int numeroDeLot(UUID lot) {
        return jdbc.sql("select numero from referentiel.lot where id = :id").param("id", lot).query(Integer.class).single();
    }

    /** Deux secteurs d'opérateurs différents (01 et 03), quelques plantations dans chacun. */
    private record Jeu(Secteur a, Secteur b, int lotA0, int lotA1, int lotB0, String p1, String p2, String p3, String pb, String pd,
                       String code1) {
    }

    private Jeu jeu() {
        Secteur a = secteur("PA", "01");
        Secteur b = secteur("PB", "03");
        int lotA0 = numeroDeLot(a.equipe().lots().get(0));
        int lotA1 = numeroDeLot(a.equipe().lots().get(1));
        int lotB0 = numeroDeLot(b.equipe().lots().get(0));
        String suffixe = UUID.randomUUID().toString().substring(0, 6);
        String c1 = "PL-A1-" + suffixe;
        UUID p1 = creerPlantation(a.equipe().operateur(), a.equipe().lots().get(0), c1, CARRE, null);
        UUID p2 = creerPlantation(a.equipe().operateur(), a.equipe().lots().get(1), "PL-A2-" + suffixe, CARRE, null);
        UUID p3 = creerPlantation(a.equipe().operateur(), a.equipe().lots().get(0), "PL-A3-" + suffixe, null, null);      // sans contour
        UUID pb = creerPlantation(b.equipe().operateur(), b.equipe().lots().get(0), "PL-B1-" + suffixe, CARRE, null);
        UUID pd = creerPlantation(a.equipe().operateur(), a.equipe().lots().get(0), "PL-D1-" + suffixe, CARRE, ANNEE);     // détruite
        return new Jeu(a, b, lotA0, lotA1, lotB0, p1.toString(), p2.toString(), p3.toString(), pb.toString(), pd.toString(), c1);
    }

    private List<Map<String, Object>> liste(RestClient c, String uri) {
        var r = c.get().uri(uri).retrieve().toEntity(LISTE);
        assertThat(statut(r)).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private HttpStatus affecter(RestClient c, String ref, UUID section) {
        var corps = new java.util.HashMap<String, Object>();
        corps.put("sectionId", section == null ? null : section.toString());
        return statut(c.put().uri("/plantations/" + ref + "/section").contentType(MediaType.APPLICATION_JSON).body(corps)
                .retrieve().toEntity(OBJET));
    }

    private UUID sectionDe(String plantation) {
        return jdbc.sql("select section_id from plantation.plantation where id_plantation = cast(:id as uuid)")
                .param("id", plantation).query(UUID.class).optional().orElse(null);
    }

    @Test
    void chacunNeVoitQueLesPlantationsDeSonTerritoire() {
        Jeu j = jeu();
        var csA = liste(j.a().cs(), "/plantations").stream().map(p -> (String) p.get("id")).toList();
        assertThat(csA).contains(j.p1(), j.p2(), j.p3()).doesNotContain(j.pb());
        var admin = liste(admin(), "/plantations").stream().map(p -> (String) p.get("id")).toList();
        assertThat(admin).contains(j.p1(), j.pb());
        // l'opérateur affiché est celui du titulaire du lot ; le contact et le numéro de pièce du planteur n'y sont jamais
        var une = liste(j.a().cs(), "/plantations?q=" + j.code1()).get(0);
        assertThat(une).containsEntry("operator", "PL01").containsEntry("lot", j.lotA0()).containsEntry("stage", "SAIGNEE")
                .containsEntry("geolocated", true).containsEntry("clone", "PB260").containsEntry("plantedYear", 2015)
                .containsEntry("tappingYear", 2018).doesNotContainKeys("sectionId", "planterPhone", "contact", "idCardNumber");
        // un moniteur du secteur voit son secteur ; le filtre par lot et la recherche affinent
        assertThat(liste(j.a().moC(), "/plantations").stream().map(p -> p.get("id")).toList()).contains(j.p1());
        assertThat(liste(j.a().cs(), "/plantations?lot=" + j.lotA1()).stream().map(p -> p.get("id")).toList())
                .contains(j.p2()).doesNotContain(j.p1());
        assertThat(liste(j.a().cs(), "/plantations?q=zzz-introuvable")).isEmpty();
        // la recherche ignore la casse et les accents
        assertThat(liste(j.a().cs(), "/plantations?q=" + j.code1().toLowerCase())).hasSize(1);
    }

    @Test
    void lesPlantationsDetruitesRestentListeesEtSeFiltrentParStade() {
        Jeu j = jeu();
        var toutes = liste(j.a().cs(), "/plantations");
        var detruite = toutes.stream().filter(p -> j.pd().equals(p.get("id"))).findFirst().orElseThrow();
        assertThat(detruite).containsEntry("stage", "DETRUITE").containsEntry("destroyedYear", ANNEE);
        assertThat(liste(j.a().cs(), "/plantations?stage=DETRUITE").stream().map(p -> p.get("id")).toList())
                .contains(j.pd()).doesNotContain(j.p1());
        assertThat(liste(j.a().cs(), "/plantations?stage=SAIGNEE").stream().map(p -> p.get("id")).toList())
                .contains(j.p1()).doesNotContain(j.pd());
        assertThat(statut(j.a().cs().get().uri("/plantations?stage=INCONNU").retrieve().toEntity(OBJET))).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void leChefSecteurAffecteUnePlantationASectionDeSonLotSeulement() {
        Jeu j = jeu();
        var r = j.a().cs().put().uri("/plantations/" + j.p1() + "/section").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("sectionId", j.a().section().toString())).retrieve().toEntity(OBJET);
        assertThat(statut(r)).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).containsEntry("sectionId", j.a().section().toString()).containsKey("sectionName");
        // la liste porte l'affectation
        assertThat(liste(j.a().cs(), "/plantations?q=" + j.code1()).get(0)).containsEntry("sectionId", j.a().section().toString());
        // renvoyer la même affectation : sans effet, 200
        assertThat(affecter(j.a().cs(), j.p1(), j.a().section())).isEqualTo(HttpStatus.OK);
        assertThat(sectionDe(j.p1())).isEqualTo(j.a().section());
        // une section d'un autre lot : 400, et rien ne change
        UUID sectionAutreLot = jdbc.sql("insert into referentiel.section (lot_id, numero, nom) values (:l, "
                        + "(select coalesce(max(numero), 0) + 1 from referentiel.section where lot_id = :l), :n) returning id")
                .param("l", j.a().equipe().lots().get(1)).param("n", "Lot1-" + UUID.randomUUID().toString().substring(0, 6))
                .query(UUID.class).single();
        assertThat(affecter(j.a().cs(), j.p1(), sectionAutreLot)).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(sectionDe(j.p1())).isEqualTo(j.a().section());
        // section inconnue : 400
        assertThat(affecter(j.a().cs(), j.p1(), UUID.randomUUID())).isEqualTo(HttpStatus.BAD_REQUEST);
        // une section du lot de la plantation : acceptée ; null retire l'affectation
        assertThat(affecter(j.a().cs(), j.p2(), sectionAutreLot)).isEqualTo(HttpStatus.OK);
        UUID autre = sectionDe(j.a().equipe(), "Est-" + UUID.randomUUID().toString().substring(0, 6));
        assertThat(affecter(j.a().cs(), j.p1(), autre)).isEqualTo(HttpStatus.OK);
        assertThat(sectionDe(j.p1())).isEqualTo(autre);
        assertThat(affecter(j.a().cs(), j.p1(), null)).isEqualTo(HttpStatus.OK);
        assertThat(sectionDe(j.p1())).isNull();
    }

    @Test
    void lesAffectationsRespectentLeProfilEtLePerimetre() {
        Jeu j = jeu();
        // un moniteur n'a pas la permission : 403 ; une plantation d'un autre secteur : 404
        assertThat(affecter(j.a().moC(), j.p1(), j.a().section())).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(affecter(j.a().cs(), j.pb(), j.a().section())).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(affecter(j.a().cs(), "inconnue-" + UUID.randomUUID(), j.a().section())).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(affecter(j.a().cs(), UUID.randomUUID().toString(), j.a().section())).isEqualTo(HttpStatus.NOT_FOUND);
        // l'administrateur lit mais n'affecte pas (réservé au chef secteur)
        assertThat(affecter(admin(), j.p1(), j.a().section())).isIn(HttpStatus.FORBIDDEN);
        // la route d'affectation en lot n'existe plus : « affectations » est lu comme un identifiant de plantation, la demande est refusée
        assertThat(statut(j.a().cs().put().uri("/plantations/affectations").contentType(MediaType.APPLICATION_JSON)
                .body(List.of(Map.of("plantationId", j.p1()))).retrieve().toEntity(OBJET)).is4xxClientError()).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void laCarteDonneLeCatalogueEtLesContoursDansLePerimetre() {
        Jeu j = jeu();
        // catalogue du chef secteur : son opérateur, son secteur, ses lots avec leurs sections
        var cat = liste(j.a().cs(), "/carte/catalogue");
        assertThat(cat).hasSize(1);
        assertThat(cat.get(0)).containsEntry("acronym", "PL01");
        var secteurs = (List<Map<String, Object>>) cat.get(0).get("sectors");
        assertThat(secteurs).hasSize(1).first().satisfies(s -> assertThat(s).containsEntry("code", "01"));
        var lots = (List<Map<String, Object>>) secteurs.get(0).get("lots");
        assertThat(lots.stream().filter(l -> ((Number) l.get("lot")).intValue() == j.lotA0()).findFirst().orElseThrow().get("sections"))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST).isNotEmpty();
        // l'administrateur voit au moins les deux opérateurs
        assertThat(liste(admin(), "/carte/catalogue").stream().map(o -> o.get("acronym")).toList()).contains("PL01", "PL03");

        UUID op = UUID.fromString((String) cat.get(0).get("id"));
        var carte = liste(j.a().cs(), "/carte/plantations?operatorId=" + op);
        var ids = carte.stream().map(p -> (String) p.get("id")).toList();
        assertThat(ids).contains(j.p1(), j.p2()).doesNotContain(j.p3(), j.pb(), j.pd());     // sans contour ou détruite : absente
        var p1 = carte.stream().filter(p -> j.p1().equals(p.get("id"))).findFirst().orElseThrow();
        assertThat((List<?>) p1.get("polygon")).hasSize(5);
        assertThat((List<Number>) ((List<?>) p1.get("polygon")).get(0)).extracting(Number::doubleValue).containsExactly(5.30, -4.00);
        assertThat(((Number) p1.get("hectares")).doubleValue()).isBetween(1.0, 200.0);      // calculée depuis le contour
        // les détruites ne s'affichent que sur demande
        assertThat(liste(j.a().cs(), "/carte/plantations?operatorId=" + op + "&destroyed=true").stream().map(p -> p.get("id")).toList())
                .contains(j.p1(), j.pd());
        assertThat(liste(j.a().cs(), "/carte/plantations?operatorId=" + op + "&lot=" + j.lotA1()).stream().map(p -> p.get("id")).toList())
                .contains(j.p2()).doesNotContain(j.p1());
        // un autre opérateur ou un autre secteur que le sien : 403
        UUID opB = j.b().equipe().operateur();
        assertThat(statut(j.a().cs().get().uri("/carte/plantations?operatorId=" + opB).retrieve().toEntity(OBJET))).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(statut(j.a().cs().get().uri("/carte/plantations?operatorId=" + op + "&sectorId=" + j.b().equipe().secteur())
                .retrieve().toEntity(OBJET))).isEqualTo(HttpStatus.FORBIDDEN);
        // l'administrateur choisit n'importe quel opérateur
        assertThat(liste(admin(), "/carte/plantations?operatorId=" + opB).stream().map(p -> p.get("id")).toList()).contains(j.pb());
    }
}
