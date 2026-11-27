-- Données de test pour essayer le MOBILE contre le vrai back. POUR LE DÉVELOPPEMENT UNIQUEMENT.
--
-- Le mobile n'affiche que les plannings VALIDÉS d'un technicien affecté à un territoire. Les scripts de
-- comptes ne créent ni contrat, ni affectation, ni planning : sans ce script, la connexion réussit mais
-- l'écran reste vide. Ce script crée, pour l'opérateur SAPH :
--
--   * un contrat de 3 ans (année en cours) et l'attribution du secteur 01 avec tous ses lots ;
--   * deux sections (Nord, Sud) dans le premier lot du secteur ;
--   * les affectations : CS (secteur), CF et FS (lot), MO (section Nord), CO (Nord et Sud), ES et SE (secteur) ;
--   * 8 saigneurs (recherche de participants) et un groupe de vulgarisation « Espoir » de 6 membres,
--     animé par le moniteur ;
--   * des invités choisis à la planification sur quelques lignes (conférences et visite du chef secteur,
--     visite du jour du moniteur) ;
--   * le planning VALIDÉ de l'année en cours du moniteur (SAPH-MO-00001), du contrôleur de saignée
--     (SAPH-CF-00001), du contrôleur ordinaire (SAPH-CO-00001 : visites de plantation et de conformité),
--     de l'équipe spéciale (SAPH-ES-00001 : visites d'intervention), du formateur (SAPH-FS-00001 : formation
--     initiale) et du chef secteur (SAPH-CS-00001 : visites de plantation, conférences
--     thématiques, voyage d'étude), avec des dates autour d'aujourd'hui : en retard, du jour, à venir.
--
-- Prérequis : docker/dev-admin.sql puis docker/dev-comptes-saph.sql (comptes FIRCA-AD-00001 et SAPH-*-00001).
-- Usage (depuis sysde-back) :
--   docker exec -i docker-db-1 psql -U sysde -d sysde -v ON_ERROR_STOP=1 < docker/dev-planning-mobile.sql
--
-- Relançable : ce qui existe déjà est conservé (un planning déjà présent n'est pas réécrit).
-- Connexion sur le mobile : SAPH-MO/CF/CS/CO/ES/FS-00001, mot de passe Firca-Dev-2026.
--
-- Les plantations visitées (codes 4398, 4417, 4420, 4501, 4502) sont créées chez SAPH dans le premier lot du secteur
-- (plantation.plantation) : les lignes de planning y renvoient par une vraie clé étrangère (plantation_id).
-- La formation initiale dure 20 jours : le mobile la télécharge mais ne sait pas encore l'envoyer (présence par jour).

-- Jour relatif à aujourd'hui, ramené dans l'année en cours (le planning n'accepte que des dates de son année).
CREATE FUNCTION pg_temp.jour(p_decalage integer) RETURNS date LANGUAGE sql AS $$
  SELECT LEAST(GREATEST(current_date + p_decalage, date_trunc('year', current_date)::date),
               (date_trunc('year', current_date) + interval '1 year' - interval '1 day')::date)
$$;

-- Identifiant de la plantation d'un code (celles que ce script crée chez SAPH).
CREATE FUNCTION pg_temp.plantation(p_code text) RETURNS uuid LANGUAGE sql AS $$
  SELECT id_plantation FROM plantation.plantation WHERE code_plantation = p_code AND supprime_le IS NULL
$$;

DO $$
DECLARE
    v_annee     smallint := extract(year FROM current_date);
    v_admin     uuid;
    v_cs        uuid;
    v_cf        uuid;
    v_cd        uuid;
    v_mo        uuid;
    v_saph      uuid;
    v_firca     uuid;
    v_secteur   uuid;
    v_lot       uuid;
    v_contrat   uuid;
    v_attrib    uuid;
    v_nord      uuid;
    v_sud       uuid;
    v_groupe    uuid;
    v_plan      uuid;
    v_part      uuid;
    v_fin_forma date;
    r           record;

    -- Une ligne de planning : date, activité (code), section, plantation, groupe.
    a_visite    uuid;
    a_insitu    uuid;
    a_groupe    uuid;
    a_initiale  uuid;
    a_suivi     uuid;
    a_conf      uuid;
    a_voyage    uuid;
    a_conformite uuid;
    a_interv    uuid;
    a_recyclage uuid;
BEGIN
    SELECT id INTO v_admin FROM iam.compte WHERE matricule = 'FIRCA-AD-00001' AND statut = 'ACTIF';
    SELECT id INTO v_cs    FROM iam.compte WHERE matricule = 'SAPH-CS-00001';
    SELECT id INTO v_cf    FROM iam.compte WHERE matricule = 'SAPH-CF-00001';
    SELECT id INTO v_cd    FROM iam.compte WHERE matricule = 'SAPH-CD-00001';
    SELECT id INTO v_mo    FROM iam.compte WHERE matricule = 'SAPH-MO-00001';
    IF v_admin IS NULL OR v_cs IS NULL OR v_cf IS NULL OR v_cd IS NULL OR v_mo IS NULL THEN
        RAISE EXCEPTION 'Comptes introuvables : exécutez d''abord docker/dev-admin.sql et docker/dev-comptes-saph.sql.';
    END IF;
    SELECT id INTO v_saph  FROM referentiel.operateur WHERE acronyme = 'SAPH'  AND supprime_le IS NULL;
    SELECT id INTO v_firca FROM referentiel.operateur WHERE acronyme = 'FIRCA' AND supprime_le IS NULL;
    SELECT id INTO v_secteur FROM referentiel.secteur WHERE code = '01' AND supprime_le IS NULL;
    IF v_secteur IS NULL THEN
        RAISE EXCEPTION 'Secteur 01 introuvable (migration V9).';
    END IF;
    SELECT id INTO v_lot FROM referentiel.lot WHERE secteur_id = v_secteur AND supprime_le IS NULL ORDER BY numero LIMIT 1;

    -- 1. Contrat et attribution : par l'administrateur.
    PERFORM set_config('app.compte_id', v_admin::text, true);
    SELECT c.id INTO v_contrat FROM gestion.contrat c
     WHERE c.operateur_id = v_saph AND c.supprime_le IS NULL AND c.periode @> current_date;
    IF v_contrat IS NULL THEN
        INSERT INTO gestion.contrat (reference, operateur_id, organisme_mandant_id, date_debut, date_fin)
        VALUES ('DEV-SAPH-' || v_annee, v_saph, v_firca, make_date(v_annee, 1, 1),
                (make_date(v_annee, 1, 1) + interval '3 years' - interval '1 day')::date)
        RETURNING id INTO v_contrat;
    END IF;
    SELECT id INTO v_attrib FROM gestion.attribution
     WHERE contrat_id = v_contrat AND secteur_id = v_secteur AND supprime_le IS NULL;
    IF v_attrib IS NULL THEN
        INSERT INTO gestion.attribution (contrat_id, secteur_id) VALUES (v_contrat, v_secteur) RETURNING id INTO v_attrib;
    END IF;
    INSERT INTO gestion.attribution_lot (attribution_id, contrat_id, secteur_id, lot_id)
    SELECT v_attrib, v_contrat, v_secteur, l.id
      FROM referentiel.lot l
     WHERE l.secteur_id = v_secteur AND l.supprime_le IS NULL
       AND NOT EXISTS (SELECT 1 FROM gestion.attribution_lot al WHERE al.attribution_id = v_attrib AND al.lot_id = l.id);

    -- 2. Sections : par le chef secteur.
    PERFORM set_config('app.compte_id', v_cs::text, true);
    FOR r IN SELECT * FROM (VALUES (1, 'Nord'), (2, 'Sud')) AS t(numero, nom) LOOP
        IF NOT EXISTS (SELECT 1 FROM referentiel.section WHERE lot_id = v_lot AND numero = r.numero AND supprime_le IS NULL) THEN
            INSERT INTO referentiel.section (lot_id, numero, nom) VALUES (v_lot, r.numero, r.nom);
        END IF;
    END LOOP;
    SELECT id INTO v_nord FROM referentiel.section WHERE lot_id = v_lot AND numero = 1 AND supprime_le IS NULL;
    SELECT id INTO v_sud  FROM referentiel.section WHERE lot_id = v_lot AND numero = 2 AND supprime_le IS NULL;

    -- Plantations visitées par les plannings ci-dessous (idempotent : un code déjà présent est conservé).
    INSERT INTO plantation.plantation (nom_plantation, code_plantation, operateur_id, lot_id, nom_planteur, village,
                                       annee_planting, annee_saignee, superficie_declaree_ha)
    SELECT 'Plantation ' || x.code, x.code, v_saph, v_lot, 'Planteur ' || x.code, 'Village ' || x.code, 2008, 2015, x.ha
      FROM (VALUES ('4398', 12.0), ('4417', 25.0), ('4420', 8.5), ('4501', 40.0), ('4502', 5.0)) AS x(code, ha)
     WHERE NOT EXISTS (SELECT 1 FROM plantation.plantation p WHERE p.code_plantation = x.code AND p.operateur_id = v_saph AND p.supprime_le IS NULL);

    -- 3. Affectations : par le chef secteur (un seul secteur à la fois, le moniteur n'a qu'une section).
    FOR r IN SELECT * FROM (VALUES
        ('SAPH-CS-00001', NULL::uuid, NULL::uuid),
        ('SAPH-ES-00001', NULL, NULL),
        ('SAPH-SE-00001', NULL, NULL),
        ('SAPH-CF-00001', v_lot, NULL),
        ('SAPH-FS-00001', v_lot, NULL),
        ('SAPH-MO-00001', v_lot, v_nord),
        ('SAPH-CO-00001', v_lot, v_nord),
        ('SAPH-CO-00001', v_lot, v_sud)
    ) AS t(matricule, lot_id, section_id) LOOP
        IF NOT EXISTS (
            SELECT 1 FROM iam.affectation f JOIN iam.compte c ON c.id = f.compte_id
             WHERE c.matricule = r.matricule AND f.fin IS NULL AND f.supprime_le IS NULL
               AND f.lot_id IS NOT DISTINCT FROM r.lot_id AND f.section_id IS NOT DISTINCT FROM r.section_id) THEN
            INSERT INTO iam.affectation (compte_id, operateur_id, secteur_id, lot_id, section_id)
            SELECT c.id, v_saph, v_secteur, r.lot_id, r.section_id FROM iam.compte c WHERE c.matricule = r.matricule;
        END IF;
    END LOOP;

    -- 4. Participants et groupe de vulgarisation. Le moniteur écrit ses propres participants.
    PERFORM set_config('app.compte_id', v_mo::text, true);
    FOR r IN SELECT * FROM (VALUES
        ('KOUAME', 'Jean', '07-48-12-35', 'Siporex'),
        ('TRAORE', 'Issa', '07-59-30-71', 'Bonoua'),
        ('EHUI', 'Marcel', '05-44-87-20', 'Yaokro'),
        ('N GUESSAN', 'Valentin', '78-85-55-58', 'Siporex'),
        ('TANOH', 'Yves', '78-96-36-96', 'Bonoua'),
        ('ZADI', 'Gnagne', '07-21-64-09', 'Yaokro'),
        ('BROU', 'Akissi', '78-71-66-30', 'Bonoua'),
        ('KONAN', 'Brou', '07-33-52-18', 'Yaokro')
    ) AS t(nom, prenoms, tel, village) LOOP
        IF NOT EXISTS (SELECT 1 FROM planning.participant WHERE operateur_id = v_saph AND nom = r.nom AND prenoms = r.prenoms AND supprime_le IS NULL) THEN
            INSERT INTO planning.participant (operateur_id, nom, prenoms, telephone, village)
            VALUES (v_saph, r.nom, r.prenoms, r.tel, r.village);
        END IF;
    END LOOP;

    PERFORM set_config('app.compte_id', v_cs::text, true);
    SELECT id INTO v_groupe FROM planning.groupe_vulgarisation WHERE section_id = v_nord AND nom = 'Espoir' AND supprime_le IS NULL;
    IF v_groupe IS NULL THEN
        INSERT INTO planning.groupe_vulgarisation (lot_id, section_id, nom, village, delegue, moniteur_compte_id)
        VALUES (v_lot, v_nord, 'Espoir', 'Bonoua', 'KOUAME Lisette', v_mo) RETURNING id INTO v_groupe;
    END IF;
    PERFORM set_config('app.compte_id', v_mo::text, true);
    FOR r IN SELECT * FROM (VALUES
        ('KOUAME', 'Lisette', '78-98-89-98'), ('ADJOUA', 'Brigitte', '78-12-45-60'),
        ('YAO', 'Konan', '78-33-21-87'), ('TOURE', 'Mamadou', '78-54-09-12'),
        ('BROU', 'Akissi G.', '78-71-66-30'), ('N DRI', 'Jean-Marc', '78-45-18-92')
    ) AS t(nom, prenoms, tel) LOOP
        SELECT id INTO v_part FROM planning.participant
         WHERE operateur_id = v_saph AND nom = r.nom AND prenoms = r.prenoms AND supprime_le IS NULL;
        IF v_part IS NULL THEN
            INSERT INTO planning.participant (operateur_id, nom, prenoms, telephone, village)
            VALUES (v_saph, r.nom, r.prenoms, r.tel, 'Bonoua') RETURNING id INTO v_part;
        END IF;
        IF NOT EXISTS (SELECT 1 FROM planning.membre_groupe WHERE groupe_id = v_groupe AND participant_id = v_part AND jusqu_au IS NULL) THEN
            INSERT INTO planning.membre_groupe (groupe_id, participant_id, depuis)
            VALUES (v_groupe, v_part, make_date(v_annee, 1, 1));
        END IF;
    END LOOP;

    -- 5. Plannings validés. Le technicien saisit, le chef secteur valide.
    SELECT id INTO a_visite   FROM planning.activite WHERE code = 'VISITE_PLANTATION'          AND supprime_le IS NULL;
    SELECT id INTO a_insitu   FROM planning.activite WHERE code = 'PERFECTIONNEMENT_IN_SITU'   AND supprime_le IS NULL;
    SELECT id INTO a_groupe   FROM planning.activite WHERE code = 'GROUPE_VULGARISATION'       AND supprime_le IS NULL;
    SELECT id INTO a_initiale FROM planning.activite WHERE code = 'FORMATION_INITIALE'         AND supprime_le IS NULL;
    SELECT id INTO a_suivi    FROM planning.activite WHERE code = 'SUIVI_POST_PERFECTIONNEMENT' AND supprime_le IS NULL;
    SELECT id INTO a_conf     FROM planning.activite WHERE code = 'CONFERENCE_THEMATIQUE'       AND supprime_le IS NULL;
    SELECT id INTO a_voyage   FROM planning.activite WHERE code = 'VOYAGE_ETUDE'                AND supprime_le IS NULL;
    SELECT id INTO a_conformite FROM planning.activite WHERE code = 'VISITE_CONFORMITE'          AND supprime_le IS NULL;
    SELECT id INTO a_interv   FROM planning.activite WHERE code = 'VISITE_INTERVENTION'         AND supprime_le IS NULL;
    SELECT id INTO a_recyclage FROM planning.activite WHERE code = 'RECYCLAGE_SAIGNEURS'         AND supprime_le IS NULL;

    -- Moniteur
    IF EXISTS (SELECT 1 FROM planning.plan_annuel WHERE compte_id = v_mo AND annee = v_annee AND supprime_le IS NULL) THEN
        RAISE NOTICE 'Planning % du moniteur déjà présent : conservé.', v_annee;
    ELSE
        PERFORM set_config('app.compte_id', v_mo::text, true);
        INSERT INTO planning.plan_annuel (compte_id, annee) VALUES (v_mo, v_annee) RETURNING id INTO v_plan;
        INSERT INTO planning.ligne_planning (plan_id, activite_id, date_debut, date_fin, lot_id, section_id, plantation_id, groupe_id)
        SELECT v_plan, x.activite, pg_temp.jour(x.decalage), pg_temp.jour(x.decalage), v_lot, v_nord, pg_temp.plantation(x.plantation), x.groupe
          FROM (VALUES
            (a_visite,  -5, '4398', NULL::uuid),   -- en retard
            (a_visite,   0, '4417', NULL),         -- aujourd'hui
            (a_visite,   0, '4420', NULL),
            (a_visite,  14, '4417', NULL),         -- à venir (2e visite de la même plantation)
            (a_groupe, -10, NULL,   v_groupe),     -- en retard
            (a_groupe,   1, NULL,   v_groupe),
            (a_insitu,   2, NULL,   NULL)
          ) AS x(activite, decalage, plantation, groupe);
        PERFORM set_config('app.compte_id', v_cs::text, true);
        UPDATE planning.plan_annuel SET statut = 'VALIDE', soumis_le = now(), valide_le = now(), valide_par = v_cs WHERE id = v_plan;
    END IF;

    -- Contrôleur de saignée
    IF EXISTS (SELECT 1 FROM planning.plan_annuel WHERE compte_id = v_cf AND annee = v_annee AND supprime_le IS NULL) THEN
        RAISE NOTICE 'Planning % du contrôleur de saignée déjà présent : conservé.', v_annee;
    ELSE
        PERFORM set_config('app.compte_id', v_cf::text, true);
        INSERT INTO planning.plan_annuel (compte_id, annee) VALUES (v_cf, v_annee) RETURNING id INTO v_plan;
        v_fin_forma := LEAST(pg_temp.jour(10), make_date(v_annee, 12, 31) - 19);   -- 20 jours dans l'année
        INSERT INTO planning.ligne_planning (plan_id, activite_id, date_debut, date_fin, lot_id)
        SELECT v_plan, x.activite, x.debut, x.fin, v_lot
          FROM (VALUES
            (a_insitu,   pg_temp.jour(0), pg_temp.jour(0)),
            (a_insitu,   pg_temp.jour(3), pg_temp.jour(3)),
            (a_suivi,    pg_temp.jour(1), pg_temp.jour(1)),
            (a_initiale, v_fin_forma,     v_fin_forma + 19)
          ) AS x(activite, debut, fin);
        PERFORM set_config('app.compte_id', v_cs::text, true);
        UPDATE planning.plan_annuel SET statut = 'VALIDE', soumis_le = now(), valide_le = now(), valide_par = v_cs WHERE id = v_plan;
    END IF;
    -- Chef secteur : visites de plantation, conférences thématiques, voyage d'étude (les quotas annuels
    -- du référentiel : 3 visites, 4 conférences, 4 voyages). Il saisit, le chef de département valide.
    SELECT id INTO v_plan FROM planning.plan_annuel WHERE compte_id = v_cs AND annee = v_annee AND supprime_le IS NULL;
    IF v_plan IS NOT NULL AND EXISTS (SELECT 1 FROM planning.ligne_planning WHERE plan_id = v_plan AND supprime_le IS NULL) THEN
        RAISE NOTICE 'Planning % du chef secteur déjà présent : conservé.', v_annee;
    ELSE
        -- Un planning vide en brouillon (créé à l'ouverture du compte) est réutilisé.
        PERFORM set_config('app.compte_id', v_cs::text, true);
        IF v_plan IS NULL THEN
            INSERT INTO planning.plan_annuel (compte_id, annee) VALUES (v_cs, v_annee) RETURNING id INTO v_plan;
        END IF;
        INSERT INTO planning.ligne_planning (plan_id, activite_id, date_debut, date_fin, lot_id, plantation_id)
        SELECT v_plan, x.activite, pg_temp.jour(x.decalage), pg_temp.jour(x.decalage), v_lot, pg_temp.plantation(x.plantation)
          FROM (VALUES
            (a_visite,  -4, '4398'),   -- en retard
            (a_visite,   0, '4420'),   -- aujourd'hui
            (a_visite,   7, '4417'),   -- à venir
            (a_conf,    -3, NULL),     -- en retard
            (a_conf,     2, NULL),
            (a_voyage,   5, NULL)
          ) AS x(activite, decalage, plantation);
        PERFORM set_config('app.compte_id', v_cd::text, true);
        UPDATE planning.plan_annuel SET statut = 'VALIDE', soumis_le = now(), valide_le = now(), valide_par = v_cd WHERE id = v_plan;
    END IF;
    -- Contrôleur ordinaire, équipe spéciale, formateur de saignée : un planning chacun (le chef secteur valide).
    FOR r IN SELECT * FROM (VALUES
        ('SAPH-CO-00001', 'du contrôleur ordinaire'),
        ('SAPH-ES-00001', 'de l''équipe spéciale'),
        ('SAPH-FS-00001', 'du formateur de saignée')
    ) AS t(matricule, libelle) LOOP
        SELECT id INTO v_part FROM iam.compte WHERE matricule = r.matricule;
        SELECT id INTO v_plan FROM planning.plan_annuel WHERE compte_id = v_part AND annee = v_annee AND supprime_le IS NULL;
        IF v_plan IS NOT NULL AND EXISTS (SELECT 1 FROM planning.ligne_planning WHERE plan_id = v_plan AND supprime_le IS NULL) THEN
            RAISE NOTICE 'Planning % % déjà présent : conservé.', v_annee, r.libelle;
            CONTINUE;
        END IF;
        PERFORM set_config('app.compte_id', v_part::text, true);
        IF v_plan IS NULL THEN
            INSERT INTO planning.plan_annuel (compte_id, annee) VALUES (v_part, v_annee) RETURNING id INTO v_plan;
        END IF;
        IF r.matricule = 'SAPH-CO-00001' THEN
            INSERT INTO planning.ligne_planning (plan_id, activite_id, date_debut, date_fin, lot_id, section_id, plantation_id)
            SELECT v_plan, x.activite, pg_temp.jour(x.decalage), pg_temp.jour(x.decalage), v_lot, x.section, pg_temp.plantation(x.plantation)
              FROM (VALUES
                (a_visite,     -3, v_nord, '4398'),   -- en retard
                (a_visite,      0, v_nord, '4420'),   -- aujourd'hui
                (a_conformite, -2, v_sud,  '4501'),   -- en retard
                (a_conformite,  0, v_sud,  '4502'),   -- aujourd'hui
                (a_conformite,  6, v_nord, '4417')    -- à venir
              ) AS x(activite, decalage, section, plantation);
        ELSIF r.matricule = 'SAPH-ES-00001' THEN
            INSERT INTO planning.ligne_planning (plan_id, activite_id, date_debut, date_fin, lot_id, plantation_id)
            SELECT v_plan, x.activite, pg_temp.jour(x.decalage), pg_temp.jour(x.decalage), v_lot, pg_temp.plantation(x.plantation)
              FROM (VALUES
                (a_interv, -3, '4398'),   -- en retard
                (a_interv,  0, '4420'),   -- aujourd'hui
                (a_interv,  5, '4417')    -- à venir
              ) AS x(activite, decalage, plantation);
        ELSE
            v_fin_forma := LEAST(pg_temp.jour(10), make_date(v_annee, 12, 31) - 19);   -- 20 jours dans l'année
            INSERT INTO planning.ligne_planning (plan_id, activite_id, date_debut, date_fin, lot_id)
            VALUES (v_plan, a_initiale, v_fin_forma, v_fin_forma + 19, v_lot);
        END IF;
        PERFORM set_config('app.compte_id', v_cs::text, true);
        UPDATE planning.plan_annuel SET statut = 'VALIDE', soumis_le = now(), valide_le = now(), valide_par = v_cs WHERE id = v_plan;
    END LOOP;

    -- Recyclage des saigneurs (3 jours) du contrôleur de saignée : ajouté même si son planning existe déjà
    -- (planning validé : insertion directe, sans passer par le remplacement des lignes). Idempotent.
    SELECT id INTO v_plan FROM planning.plan_annuel WHERE compte_id = v_cf AND annee = v_annee AND supprime_le IS NULL;
    IF v_plan IS NOT NULL AND NOT EXISTS (SELECT 1 FROM planning.ligne_planning WHERE plan_id = v_plan AND activite_id = a_recyclage AND supprime_le IS NULL) THEN
        PERFORM set_config('app.compte_id', v_cf::text, true);
        INSERT INTO planning.ligne_planning (plan_id, activite_id, date_debut, date_fin, lot_id)
        VALUES (v_plan, a_recyclage, pg_temp.jour(0), LEAST(pg_temp.jour(0) + 2, make_date(v_annee, 12, 31)), v_lot);
    END IF;

    -- 6. Invités choisis à la planification (toute activité peut en avoir) : conférences et visite du chef
    -- secteur, visite du jour du moniteur. Idempotent.
    PERFORM set_config('app.compte_id', v_cs::text, true);
    INSERT INTO planning.ligne_invite (ligne_id, participant_id)
    SELECT l.id, p.id
      FROM planning.ligne_planning l
      JOIN planning.plan_annuel pa ON pa.id = l.plan_id
      JOIN planning.activite a ON a.id = l.activite_id
      JOIN planning.participant p ON p.operateur_id = v_saph AND p.supprime_le IS NULL
     WHERE l.supprime_le IS NULL AND pa.annee = v_annee
       AND ((pa.compte_id = v_cs AND a.code IN ('CONFERENCE_THEMATIQUE', 'VOYAGE_ETUDE') AND p.nom IN ('KOUAME', 'TRAORE', 'EHUI', 'TANOH'))
         OR (pa.compte_id = v_cs AND a.code = 'VISITE_PLANTATION' AND l.plantation_id = pg_temp.plantation('4420') AND p.nom IN ('KOUAME', 'ZADI'))
         OR (pa.compte_id = v_mo AND a.code = 'VISITE_PLANTATION' AND l.plantation_id = pg_temp.plantation('4417') AND p.nom IN ('BROU', 'KONAN')))
    ON CONFLICT DO NOTHING;
END $$;

SELECT c.matricule, c.profil, p.statut AS planning, count(l.id) AS lignes
  FROM iam.compte c
  JOIN planning.plan_annuel p ON p.compte_id = c.id AND p.supprime_le IS NULL
  LEFT JOIN planning.ligne_planning l ON l.plan_id = p.id AND l.supprime_le IS NULL
 GROUP BY c.matricule, c.profil, p.statut
 ORDER BY c.matricule;
