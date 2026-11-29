package ci.sysde.reporting;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import ci.sysde.common.BusinessException;
import ci.sysde.planning.PlanningService;
import ci.sysde.reporting.SuiviDtos.AccountTracking;
import ci.sysde.reporting.SuiviDtos.Technician;
import ci.sysde.reporting.SuiviDtos.TechnicianTracking;
import ci.sysde.reporting.SuiviDtos.TrackedActivity;
import ci.sysde.security.Acteur;
import ci.sysde.security.PerimetreService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Constater qu'une activité prévue a bien été faite. Mêmes anomalies que le reporting, mêmes équipes que le planning : chacun les
 * siennes ; le chef secteur, les siennes et celles de ses collaborateurs ; la secrétaire, celles de l'équipe, chef secteur compris.
 */
@Service
class SuiviService {

    private record Ligne(UUID compteId, TrackedActivity activite) {
    }

    private final JdbcClient jdbc;
    private final PerimetreService perimetres;
    private final ReportingService reporting;

    SuiviService(JdbcClient jdbc, PerimetreService perimetres, ReportingService reporting) {
        this.jdbc = jdbc;
        this.perimetres = perimetres;
        this.reporting = reporting;
    }

    @Transactional(readOnly = true)
    AccountTracking compte(Acteur acteur, UUID compteId, Integer annee) {
        int an = annee(annee);
        Technician personne;
        if (compteId == null || compteId.equals(acteur.compteId())) {
            personne = soi(acteur);
        } else {
            personne = collaborateurs(acteur).stream().filter(t -> t.accountId().equals(compteId)).findFirst()
                    .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "INTROUVABLE", "Collaborateur introuvable."));
        }
        return new AccountTracking(personne, an, activites(List.of(personne.accountId()), an).stream().map(Ligne::activite).toList());
    }

    @Transactional(readOnly = true)
    List<TechnicianTracking> equipe(Acteur acteur, Integer annee) {
        int an = annee(annee);
        if (!acteur.estProfil(Acteur.CHEF_SECTEUR, "SE")) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "ACCES_REFUSE", "Le suivi de l'équipe est réservé au chef secteur et à la secrétaire.");
        }
        List<Technician> equipe = new ArrayList<>();
        if (acteur.estProfil(Acteur.CHEF_SECTEUR)) {
            equipe.add(soi(acteur));
        }
        equipe.addAll(collaborateurs(acteur));
        if (equipe.isEmpty()) {
            return List.of();
        }
        Map<UUID, List<TrackedActivity>> parCompte = activites(equipe.stream().map(Technician::accountId).toList(), an).stream()
                .collect(Collectors.groupingBy(Ligne::compteId, Collectors.mapping(Ligne::activite, Collectors.toList())));
        return equipe.stream().map(t -> {
            List<TrackedActivity> a = parCompte.getOrDefault(t.accountId(), List.of());
            List<TrackedActivity> prevues = a.stream().filter(x -> !x.spontaneous()).toList();
            return new TechnicianTracking(t.accountId(), t.matricule(), t.profile(), t.lastName(), t.firstName(),
                    t.accountId().equals(acteur.compteId()), prevues.size(),
                    (int) prevues.stream().filter(x -> "REALISEE".equals(x.state())).count(),
                    (int) prevues.stream().filter(x -> "EN_RETARD".equals(x.state())).count(),
                    (int) a.stream().filter(x -> x.anomaly() != null).count(),
                    a.size() - prevues.size());
        }).toList();
    }

    private List<Ligne> activites(Collection<UUID> comptes, int annee) {
        LocalDate aujourdhui = LocalDate.now(ZoneOffset.UTC);
        return jdbc.sql("select t.ligne_id, t.realisation_id, t.spontanee, t.compte_id, t.activite_id, a.libelle, a.categorie, t.prevue_le,"
                        + " l.date_fin, lo.numero as lot, se.nom as section, g.nom as groupe, pl.nom_plantation, r.statut, t.realisee_le, t.anomalie,"
                        + " r.latitude is not null as situee,"
                        + " (select count(*) from planning.photo_realisation f where f.realisation_id = r.id) as photos,"
                        + " (select count(distinct pr.participant_id) from planning.presence pr where pr.realisation_id = r.id and pr.present) as presents,"
                        + " a.code, v.version as rapport_version, v.pdf_cle, v.donnees -> 'controller' ->> 'signed' as visa"
                        + " from (" + ReportingService.ACTIVITES_SUIVIES + " union all " + ReportingService.ACTIVITES_SPONTANEES + ") t"
                        + " join planning.activite a on a.id = t.activite_id"
                        + " left join planning.ligne_planning l on l.id = t.ligne_id"
                        + " left join planning.realisation r on r.id = t.realisation_id"
                        + " left join lateral (select x.version, x.pdf_cle, x.donnees from planning.rapport_visite x where x.realisation_id = r.id"
                        + "                    order by x.version desc limit 1) v on true"
                        + " left join referentiel.lot lo on lo.id = l.lot_id"
                        + " left join referentiel.section se on se.id = l.section_id"
                        + " left join planning.groupe_vulgarisation g on g.id = l.groupe_id"
                        + " left join plantation.plantation pl on pl.id_plantation = coalesce(l.plantation_id, r.plantation_id)"
                        + " where t.compte_id in (:comptes)"
                        + " order by coalesce(t.prevue_le, t.realisee_le), coalesce(t.ligne_id, t.realisation_id)")
                .param("du", LocalDate.of(annee, 1, 1)).param("au", LocalDate.of(annee + 1, 1, 1)).param("seuil", reporting.seuil())
                .param("comptes", comptes)
                .query((rs, n) -> {
                    LocalDate fin = rs.getObject("date_fin", LocalDate.class);
                    String statut = rs.getString("statut");
                    String etat = "TERMINEE".equals(statut) ? "REALISEE"
                            : statut != null ? "EN_COURS"
                            : fin.isBefore(aujourdhui) ? "EN_RETARD" : "A_VENIR";
                    boolean aRapport = rs.getObject("rapport_version") != null;
                    String rapport = !"VISITE_PLANTATION".equals(rs.getString("code")) || !"REALISEE".equals(etat) ? null
                            : !aRapport ? "AUCUN" : rs.getString("pdf_cle") == null ? "PDF_ATTENDU" : "DISPONIBLE";
                    return new Ligne(rs.getObject("compte_id", UUID.class), new TrackedActivity(rs.getObject("ligne_id", UUID.class),
                            rs.getObject("realisation_id", UUID.class), rs.getBoolean("spontanee"), rs.getObject("activite_id", UUID.class),
                            rs.getString("libelle"), rs.getString("categorie"), rs.getObject("prevue_le", LocalDate.class), fin,
                            rs.getObject("lot", Integer.class), vide(rs.getString("section")), rs.getString("groupe"),
                            rs.getString("nom_plantation"), etat, rs.getObject("realisee_le", LocalDate.class), rs.getString("anomalie"),
                            rs.getBoolean("situee"), rs.getInt("photos"), rs.getInt("presents"), rapport,
                            aRapport ? !"true".equals(rs.getString("visa")) : null));
                })
                .list();
    }

    private Technician soi(Acteur acteur) {
        return jdbc.sql(PERSONNES + " where c.id = :id").param("id", acteur.compteId()).query(SuiviService::personne).single();
    }

    /** Les collaborateurs que le chef secteur ou la secrétaire peut consulter ; vide pour les autres profils. */
    private List<Technician> collaborateurs(Acteur acteur) {
        boolean cs = acteur.estProfil(Acteur.CHEF_SECTEUR);
        if (!cs && !acteur.estProfil("SE")) {
            return List.of();
        }
        Set<UUID> secteurs = perimetres.de(acteur).secteursEntiers();
        if (secteurs.isEmpty()) {
            return List.of();
        }
        return jdbc.sql(PERSONNES + """
                         where c.statut = 'ACTIF' and c.supprime_le is null and c.operateur_id = :op and c.id <> :self
                           and c.profil in (:profils)
                           and exists (select 1 from iam.affectation f where f.compte_id = c.id and f.fin is null
                                          and f.supprime_le is null and f.secteur_id in (:secteurs))
                         order by u.nom, u.prenoms, c.id
                        """)
                .param("op", acteur.operateurId()).param("self", acteur.compteId())
                .param("profils", cs ? PlanningService.EQUIPE_DU_CS : PlanningService.EQUIPE_DE_LA_SECRETAIRE)
                .param("secteurs", secteurs)
                .query(SuiviService::personne).list();
    }

    private static final String PERSONNES = """
            select c.id, c.matricule, c.profil, u.nom, u.prenoms
              from iam.compte c join iam.utilisateur u on u.id = c.utilisateur_id""";

    private static Technician personne(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Technician(rs.getObject("id", UUID.class), rs.getString("matricule"), rs.getString("profil").strip(),
                rs.getString("nom"), rs.getString("prenoms"));
    }

    private static String vide(String t) {
        return t == null || t.isBlank() ? null : t;
    }

    private static int annee(Integer annee) {
        int an = annee == null ? LocalDate.now(ZoneOffset.UTC).getYear() : annee;
        if (an < 2000 || an > 2100) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE", "Année invalide.");
        }
        return an;
    }
}
