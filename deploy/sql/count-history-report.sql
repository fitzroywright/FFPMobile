-- Supply @SheetID as a bigint parameter from a read-only Manager reporting context.
SELECT h.CountSheetID, h.SubmissionNumber, h.ID AS SubmissionID,
       h.SubmittedDate AS AcceptedUtc, h.SubmittedBy, h.DeviceID,
       i.CountSheetItemID, i.Code, i.Name, i.Description, i.UnitOfMeasureID,
       i.ConditionTypeID, i.ExpiryDate, i.Quantity, i.ClientID
FROM dbo.CountSheetSubmissions h
JOIN dbo.CountSheetSubmissionItems i ON i.SubmissionID=h.ID
WHERE h.CountSheetID=@SheetID
ORDER BY h.SubmissionNumber, i.CountSheetItemID;
