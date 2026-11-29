package ci.sysde.mobile;

import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import ci.sysde.common.BusinessException;
import ci.sysde.mobile.MobileDtos.Bundle;
import ci.sysde.mobile.MobileDtos.Me;
import ci.sysde.mobile.MobileDtos.PlannedVisit;
import ci.sysde.mobile.MobileDtos.RealisationState;
import ci.sysde.mobile.MobileDtos.SyncReport;
import ci.sysde.mobile.MobileDtos.VisitSheet;
import ci.sysde.planning.PlanningDtos.AnnualPlan;
import ci.sysde.planning.PlanningService;
import ci.sysde.realisation.RealisationService;
import ci.sysde.referentiel.SecteurService;
import ci.sysde.referentiel.SectionService;
import ci.sysde.security.Acteur;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * API du mobile : paquet de départ (tout ce qu'il faut pour travailler hors ligne, dans le périmètre du compte, relu en
 * base) et signal de synchronisation. Aucune règle propre : on assemble ce que les autres modules servent déjà.
 */
@Service
class MobileService {

    private final JdbcClient jdbc;
    private final Clock horloge;
    private final PlanningService planning;
    private final RealisationService realisations;
    private final SecteurService secteurs;
    private final SectionService sections;

    MobileService(JdbcClient jdbc, Clock horloge, PlanningService planning, RealisationService realisations,
                  SecteurService secteurs, SectionService sections) {
        this.jdbc = jdbc;
        this.horloge = horloge;
        this.planning = planning;
        this.realisations = realisations;
        this.secteurs = secteurs;
        this.sections = sections;
    }

    @Transactional
    Bundle amorcage(Acteur acteur, Integer annee) {
        int an = annee != null ? annee : OffsetDateTime.now(horloge).getYear();
        if (an < 2000 || an > 2100) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE", "Année invalide.");
        }
        AnnualPlan plan = null;
        List<RealisationState> etats = List.of();
        if (planning.aUnPlanning(acteur)) {
            plan = planning.monPlanning(acteur, an);
            etats = jdbc.sql("""
                            select r.id, r.ligne_id, r.statut, r.version
                              from planning.realisation r
                              left join planning.ligne_planning l on l.id = r.ligne_id
                              left join planning.plan_annuel p on p.id = l.plan_id
                             where r.compte_id = :compte and r.supprime_le is null
                               and (p.annee = :annee or (r.ligne_id is null and extract(year from r.debut_le at time zone 'UTC') = :annee))
                             order by r.id
                            """)
                    .param("compte", acteur.compteId()).param("annee", an)
                    .query((rs, n) -> new RealisationState(rs.getObject("id", java.util.UUID.class),
                            rs.getObject("ligne_id", java.util.UUID.class), rs.getString("statut"), rs.getLong("version")))
                    .list();
        }
        long nonLues = jdbc.sql("select count(*) from iam.notification where compte_id = :c and not lue")
                .param("c", acteur.compteId()).query(Long.class).single();
        return new Bundle(OffsetDateTime.now(horloge), an,
                new Me(acteur.compteId(), acteur.matricule(), acteur.profil(), acteur.operateurId()), plan,
                planning.activitesRealisables(acteur), realisations.criteres(), secteurs.secteurs(acteur), secteurs.lots(acteur),
                sections.sections(acteur), sections.groupes(acteur), etats, nonLues, logos(acteur), fiches(acteur, an));
    }

    /** Les visites de plantation du planning de l'année, groupées par plantation, avec ce qui préremplit le rapport. */
    private List<VisitSheet> fiches(Acteur acteur, int annee) {
        record Visite(String plantation, PlannedVisit visite) {
        }
        var programme = jdbc.sql("""
                        select l.plantation_id::text as plantation, l.id, l.date_debut,
                               (r.debut_le at time zone 'UTC')::date as realisee_le
                          from planning.ligne_planning l
                          join planning.plan_annuel p on p.id = l.plan_id
                          join planning.activite a on a.id = l.activite_id
                          left join planning.realisation r on r.ligne_id = l.id and r.supprime_le is null and r.statut = 'TERMINEE'
                         where p.compte_id = :compte and p.annee = :annee and p.supprime_le is null and l.supprime_le is null
                           and a.code = 'VISITE_PLANTATION' and l.plantation_id is not null
                         order by l.date_debut, l.id
                        """)
                .param("compte", acteur.compteId()).param("annee", annee)
                .query((rs, n) -> new Visite(rs.getString("plantation"), new PlannedVisit(rs.getObject("id", UUID.class),
                        rs.getObject("date_debut", LocalDate.class), rs.getObject("realisee_le", LocalDate.class))))
                .list().stream()
                .collect(Collectors.groupingBy(Visite::plantation, LinkedHashMap::new, Collectors.mapping(Visite::visite, Collectors.toList())));
        if (programme.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("""
                        select id_plantation::text as id, nom_plantation, code_plantation, nom_planteur, num_nat_planteur, village,
                               ref_secteur, nom_secteur, numero_lot, nom_section, superficie_ha, annee_planting, annee_saignee, clone
                          from plantation.v_plantation where id_plantation::text in (:ids)
                         order by nom_plantation, id_plantation
                        """)
                .param("ids", programme.keySet())
                .query((rs, n) -> {
                    List<PlannedVisit> visites = programme.get(rs.getString("id"));
                    return new VisitSheet(rs.getString("id"), rs.getString("nom_plantation"), rs.getString("code_plantation"),
                            rs.getString("nom_planteur"), rs.getString("num_nat_planteur"), rs.getString("village"),
                            rs.getString("ref_secteur"), rs.getString("nom_secteur"), rs.getInt("numero_lot"), rs.getString("nom_section"),
                            rs.getBigDecimal("superficie_ha"), rs.getObject("annee_planting", Integer.class),
                            rs.getObject("annee_saignee", Integer.class), rs.getString("clone"),
                            visites.subList(0, Math.min(5, visites.size())));
                })
                .list();
    }

    private java.util.List<ci.sysde.mobile.MobileDtos.Logo> logos(Acteur acteur) {
        return jdbc.sql("""
                        select id, acronyme, type, logo_empreinte from referentiel.operateur
                         where supprime_le is null and logo_cle is not null and (id = :op or type = 'ORGANISME')
                         order by type, acronyme
                        """)
                .param("op", acteur.operateurId())
                .query((rs, n) -> new ci.sysde.mobile.MobileDtos.Logo(rs.getObject("id", java.util.UUID.class), rs.getString("acronyme"),
                        rs.getString("type"), rs.getString("logo_empreinte").strip()))
                .list();
    }

    /** Signal de synchronisation : (compte, appareil) créé ou mis à jour. Sert au suivi du chef secteur. */
    @Transactional
    void signaler(Acteur acteur, SyncReport in) {
        jdbc.sql("""
                        insert into iam.appareil (id, compte_id, modele, systeme, version_application, en_attente, derniere_synchro_le)
                        values (:id, :compte, :modele, :systeme, :version, :attente, now())
                        on conflict (compte_id, id) do update
                           set modele = coalesce(excluded.modele, iam.appareil.modele),
                               systeme = coalesce(excluded.systeme, iam.appareil.systeme),
                               version_application = coalesce(excluded.version_application, iam.appareil.version_application),
                               en_attente = excluded.en_attente, derniere_synchro_le = now()
                        """)
                .param("id", in.deviceId()).param("compte", acteur.compteId()).param("modele", in.model())
                .param("systeme", in.system()).param("version", in.appVersion()).param("attente", in.pending())
                .update();
    }
}
