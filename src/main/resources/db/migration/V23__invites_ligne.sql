-- Invités d'une ligne de planning : les participants que le titulaire choisit à la planification d'une activité,
-- quelle qu'elle soit (visite, formation, rencontre). Le mobile les reçoit avec la ligne et les propose d'emblée
-- dans la liste de présence, avec les membres du groupe le cas échéant ; l'agent peut en ajouter d'autres sur place.
--
-- Une ligne remplacée (le planning est réenregistré en bloc) laisse ses invités à l'ancienne ligne, qui n'est
-- plus lue : seuls ceux des lignes non supprimées sont servis.
CREATE TABLE planning.ligne_invite (
    ligne_id       uuid        NOT NULL REFERENCES planning.ligne_planning (id),
    participant_id uuid        NOT NULL REFERENCES planning.participant (id),
    cree_le        timestamptz NOT NULL DEFAULT now(),
    cree_par       uuid,
    PRIMARY KEY (ligne_id, participant_id)
);

CREATE INDEX ix_ligne_invite_participant ON planning.ligne_invite (participant_id);

CREATE TRIGGER trg_audit AFTER INSERT OR UPDATE OR DELETE ON planning.ligne_invite
    FOR EACH ROW EXECUTE FUNCTION audit.enregistrer();

COMMENT ON TABLE planning.ligne_invite IS 'Participants invités à une ligne de planning.';
